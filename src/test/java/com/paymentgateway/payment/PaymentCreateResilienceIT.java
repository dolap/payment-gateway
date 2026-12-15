package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * What happens to POST /payments when the provider is slow, down, declining or the process dies, against a
 * fake Stripe that deduplicates by Idempotency-Key exactly as the real one does. The invariant in every
 * scenario: <b>at most one charge per payment</b>, however many requests and attempts it took.
 */
class PaymentCreateResilienceIT extends AbstractApiIT {

    private static final String BODY = createBody(1000, "USD");

    // ---------- helpers ----------

    private void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(25);
        }
    }

    private String keyStatus(String key) {
        return jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE idempotency_key = ?", String.class, key);
    }

    private int keyAttempt(String key) {
        return jdbc.queryForObject("SELECT attempt FROM idempotency_keys WHERE idempotency_key = ?", Integer.class, key);
    }

    private boolean leaseHeld(String key) {
        return jdbc.queryForObject(
                "SELECT coalesce(locked_until > clock_timestamp(), false) FROM idempotency_keys WHERE idempotency_key = ?",
                Boolean.class,
                key);
    }

    private Map<String, Object> onlyPayment() {
        List<Map<String, Object>> rows =
                jdbc.queryForList("SELECT id::text AS id, status, provider, provider_reference, failure_reason FROM payments");
        assertThat(rows).as("exactly one payment row").hasSize(1);
        return rows.get(0);
    }

    // ---------- concurrent duplicates ----------

    @Test
    void concurrentDuplicateCreatesReachTheProviderExactlyOnce() throws Exception {
        STRIPE.respondAfter(400); // keeps the first attempt in flight while the duplicates arrive
        String key = newKey();

        List<ResponseEntity<String>> responses = concurrently(CONCURRENCY, i -> post("/payments", key, BODY));

        assertThat(countWithStatus(responses, 201) + countWithStatus(responses, 409))
                .as("every caller got either the result or an honest 409: no 5xx, no hang")
                .isEqualTo(CONCURRENCY);
        assertThat(responses.stream()
                        .filter(r -> r.getStatusCode().value() == 201 && r.getHeaders().getFirst(REPLAYED) == null)
                        .count())
                .as("exactly one request executed").isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 201).map(ResponseEntity::getBody).distinct())
                .as("everyone who got a 201 got the very same payment").hasSize(1);
        for (ResponseEntity<String> conflict : responses.stream().filter(r -> r.getStatusCode().value() == 409).toList()) {
            assertThat(json(conflict).get("code").asText()).isEqualTo("idempotency_request_in_progress");
        }
        assertThat(STRIPE.requestCount()).as("the provider heard from one attempt only").isEqualTo(1);
        assertThat(STRIPE.chargesCreated()).isEqualTo(1);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(count("idempotency_keys")).isEqualTo(1);

        // Once finished, any later duplicate is a plain replay.
        ResponseEntity<String> later = post("/payments", key, BODY);
        assertThat(later.getStatusCode().value()).isEqualTo(201);
        assertThat(later.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        assertThat(STRIPE.requestCount()).isEqualTo(1);
    }

    @Test
    void aDuplicateArrivingWhileTheProviderCallIsInFlightGets409ThenALaterOneReplays() throws Exception {
        STRIPE.respondAfter(600);
        String key = newKey();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ResponseEntity<String>> first = pool.submit(() -> post("/payments", key, BODY));
            awaitTrue("the first attempt to reach the provider", () -> STRIPE.requestCount() == 1);
            assertThat(keyStatus(key)).as("claimed and committed before the provider call").isEqualTo("IN_PROGRESS");
            assertThat(leaseHeld(key)).isTrue();

            ResponseEntity<String> duplicate = post("/payments", key, BODY);

            assertThat(duplicate.getStatusCode().value()).isEqualTo(409);
            assertThat(json(duplicate).get("code").asText()).isEqualTo("idempotency_request_in_progress");
            assertThat(STRIPE.requestCount()).as("the duplicate never reached the provider").isEqualTo(1);

            ResponseEntity<String> original = first.get(10, TimeUnit.SECONDS);
            assertThat(original.getStatusCode().value()).isEqualTo(201);

            ResponseEntity<String> replay = post("/payments", key, BODY);
            assertThat(replay.getStatusCode().value()).isEqualTo(201);
            assertThat(replay.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
            assertThat(replay.getBody()).isEqualTo(original.getBody());
            assertThat(STRIPE.requestCount()).isEqualTo(1);
            assertThat(STRIPE.chargesCreated()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- provider failures the process survives ----------

    @Test
    void aProviderTimeoutIs503AndTheRetryResumesTheSamePaymentWithoutASecondCharge() throws Exception {
        STRIPE.respondAfter(2500); // longer than the 1s read timeout: Stripe charges, but we never hear back
        String key = newKey();

        ResponseEntity<String> timedOut = post("/payments", key, BODY);

        assertThat(timedOut.getStatusCode().value()).isEqualTo(503);
        assertThat(json(timedOut).get("code").asText()).isEqualTo("provider_unavailable");
        assertThat(STRIPE.chargesCreated()).as("the charge exists although we never saw the answer").isEqualTo(1);
        Map<String, Object> pending = onlyPayment();
        assertThat(pending).containsEntry("status", "CREATED").containsEntry("provider", "stripe");
        assertThat(pending.get("provider_reference")).isNull();
        assertThat(keyStatus(key)).isEqualTo("IN_PROGRESS");
        assertThat(leaseHeld(key)).as("released on failure, so the client can retry right away").isFalse();

        STRIPE.respondAfter(0);
        ResponseEntity<String> retry = post("/payments", key, BODY); // immediately, same key

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst(REPLAYED)).as("a fresh execution, not a replay").isNull();
        JsonNode payment = json(retry);
        assertThat(payment.get("id").asText()).as("the same payment, resumed").isEqualTo(pending.get("id"));
        assertThat(payment.get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(payment.get("providerReference").asText()).isEqualTo(STRIPE.chargeIdFor(key));
        assertThat(STRIPE.chargesCreated()).as("never a second charge").isEqualTo(1);
        assertThat(STRIPE.requestKeys()).as("both attempts carried the same provider key").containsExactly(key, key);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(keyAttempt(key)).isEqualTo(2);
        assertThat(keyStatus(key)).isEqualTo("COMPLETED");
    }

    @Test
    void aProviderServerErrorIs503AndTheRetrySucceeds() throws Exception {
        STRIPE.failNext(1, 500);
        String key = newKey();

        ResponseEntity<String> failed = post("/payments", key, BODY);

        assertThat(failed.getStatusCode().value()).isEqualTo(503);
        assertThat(STRIPE.chargesCreated()).isZero();
        assertThat(leaseHeld(key)).isFalse();

        ResponseEntity<String> retry = post("/payments", key, BODY);

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(json(retry).get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(STRIPE.chargesCreated()).isEqualTo(1);
        assertThat(STRIPE.requestKeys()).containsExactly(key, key);
        assertThat(count("payments")).isEqualTo(1);
    }

    @Test
    void aDeclineIsAFailedPaymentThatIsReplayedWithoutCallingTheProviderAgain() throws Exception {
        STRIPE.declineWith("insufficient_funds");
        String key = newKey();

        ResponseEntity<String> declined = post("/payments", key, BODY);

        assertThat(declined.getStatusCode().value()).isEqualTo(201);
        JsonNode payment = json(declined);
        assertThat(payment.get("status").asText()).isEqualTo("FAILED");
        assertThat(payment.get("failureReason").asText()).isEqualTo("insufficient_funds");
        assertThat(payment.get("providerReference").isNull()).isTrue();
        assertThat(onlyPayment()).containsEntry("status", "FAILED");
        assertThat(STRIPE.chargesCreated()).isZero();

        ResponseEntity<String> replay = post("/payments", key, BODY);

        assertThat(replay.getBody()).isEqualTo(declined.getBody());
        assertThat(replay.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        assertThat(STRIPE.requestCount()).isEqualTo(1);
    }

    @Test
    void aProviderThatRejectsTheRequestFailsThePaymentAndIsNotRetried() throws Exception {
        STRIPE.failNext(1, 400); // e.g. a bug or bad credentials on our side: retrying cannot help
        String key = newKey();

        ResponseEntity<String> r = post("/payments", key, BODY);

        assertThat(r.getStatusCode().value()).isEqualTo(201);
        assertThat(json(r).get("status").asText()).isEqualTo("FAILED");
        assertThat(json(r).get("failureReason").asText()).isEqualTo("provider_rejected");
        assertThat(keyStatus(key)).isEqualTo("COMPLETED");

        assertThat(post("/payments", key, BODY).getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        assertThat(STRIPE.requestCount()).isEqualTo(1);
    }

    // ---------- crash ----------

    @Test
    void aCrashAfterTheProviderCallButBeforeTheResultIsSavedIsRecoveredWithoutADoubleCharge() throws Exception {
        String key = newKey();
        CRASH_AFTER_NEXT_AUTHORIZE.set(true); // Stripe will answer, then the process "dies" before saving anything

        ResponseEntity<String> crashed = post("/payments", key, BODY);

        assertThat(crashed.getStatusCode().is5xxServerError()).isTrue();
        assertThat(STRIPE.chargesCreated()).as("the funds are authorized at Stripe").isEqualTo(1);
        Map<String, Object> orphan = onlyPayment();
        assertThat(orphan).as("but we never recorded it").containsEntry("status", "CREATED");
        assertThat(orphan.get("provider_reference")).isNull();
        assertThat(keyStatus(key)).isEqualTo("IN_PROGRESS");
        assertThat(leaseHeld(key)).as("a crash cannot release its lease").isTrue();
        assertThat(keyAttempt(key)).isEqualTo(1);

        // Retrying straight away is told to wait: the lease says someone may still be working on it.
        ResponseEntity<String> tooSoon = post("/payments", key, BODY);
        assertThat(tooSoon.getStatusCode().value()).isEqualTo(409);
        assertThat(json(tooSoon).get("code").asText()).isEqualTo("idempotency_request_in_progress");
        assertThat(STRIPE.requestCount()).isEqualTo(1);

        awaitTrue("the lease to expire", () -> !leaseHeld(key)); // real expiry, no shortcuts

        ResponseEntity<String> recovered = post("/payments", key, BODY);

        assertThat(recovered.getStatusCode().value()).isEqualTo(201);
        assertThat(recovered.getHeaders().getFirst(REPLAYED)).isNull();
        JsonNode payment = json(recovered);
        assertThat(payment.get("id").asText()).as("the orphaned payment was resumed, not duplicated").isEqualTo(orphan.get("id"));
        assertThat(payment.get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(payment.get("providerReference").asText()).isEqualTo(STRIPE.chargeIdFor(key));
        assertThat(STRIPE.chargesCreated()).as("recovery did NOT charge again").isEqualTo(1);
        assertThat(STRIPE.requestKeys()).as("the retry carried the same provider key, so Stripe deduplicated")
                .containsExactly(key, key);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(keyAttempt(key)).isEqualTo(2);
        assertThat(keyStatus(key)).isEqualTo("COMPLETED");

        ResponseEntity<String> replay = post("/payments", key, BODY);
        assertThat(replay.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(recovered.getBody());
        assertThat(STRIPE.requestCount()).isEqualTo(2);
    }
}
