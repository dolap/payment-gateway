package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * Capture and refund go to the payment's provider through the same claim / call / complete protocol as
 * create. Against a fake Stripe that deduplicates by Idempotency-Key, the invariant in every scenario is
 * <b>at most one capture per payment, and refunds that never add up to more than was captured</b>.
 */
class PaymentCaptureRefundIT extends AbstractApiIT {

    /** Idempotency keys of the Stripe requests made after the first {@code skip} (the create). */
    private List<String> stripeKeysAfter(int skip) {
        return STRIPE.requestKeys().subList(skip, STRIPE.requestCount());
    }

    /** The key Stripe sees for a capture / refund made with client key {@code key}. */
    private static String ck(String key) {
        return "capture:" + key;
    }

    private static String rk(String key) {
        return "refund:" + key;
    }

    private String errorCode(ResponseEntity<String> r) throws Exception {
        return json(r).get("code").asText();
    }

    @Nested
    class Capture {

        @Test
        void isSentToStripeWithTheClientsKey() throws Exception {
            String id = createPayment(1000);
            String key = newKey();

            ResponseEntity<String> r = post("/payments/" + id + "/capture", key, null);

            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(json(r).get("status").asText()).isEqualTo("CAPTURED");
            assertThat(STRIPE.capturesApplied()).isEqualTo(1);
            assertThat(stripeKeysAfter(1)).containsExactly(ck(key));
            assertThat(row(id)).containsEntry("status", "CAPTURED").containsEntry("pending_operation", null);
        }

        @Test
        void aTimeoutKeepsThePaymentReservedAndTheRetryCapturesExactlyOnce() throws Exception {
            String id = createPayment(1000);
            String key = newKey();
            STRIPE.respondAfter(2500); // Stripe captures, but we never hear back

            ResponseEntity<String> timedOut = post("/payments/" + id + "/capture", key, null);

            assertThat(timedOut.getStatusCode().value()).isEqualTo(503);
            assertThat(STRIPE.capturesApplied()).as("captured at Stripe although we never saw the answer").isEqualTo(1);
            assertThat(row(id)).as("not yet known to us: still AUTHORIZED, with the capture reserved")
                    .containsEntry("status", "AUTHORIZED")
                    .containsEntry("pending_operation", "CAPTURE");
            assertThat(leaseHeld(key)).isFalse();

            // Someone else cannot slip a second capture in while this one is unresolved.
            int requestsBefore = STRIPE.requestCount();
            ResponseEntity<String> other = post("/payments/" + id + "/capture", newKey(), null);
            assertThat(other.getStatusCode().value()).isEqualTo(409);
            assertThat(errorCode(other)).isEqualTo("payment_operation_in_progress");
            assertThat(STRIPE.requestCount()).as("turned away locally").isEqualTo(requestsBefore);

            STRIPE.respondAfter(0);
            ResponseEntity<String> retry = post("/payments/" + id + "/capture", key, null);

            assertThat(retry.getStatusCode().value()).isEqualTo(200);
            assertThat(retry.getHeaders().getFirst(REPLAYED)).isNull();
            assertThat(json(retry).get("status").asText()).isEqualTo("CAPTURED");
            assertThat(STRIPE.capturesApplied()).as("never a second capture").isEqualTo(1);
            assertThat(stripeKeysAfter(1)).containsExactly(ck(key), ck(key));
            assertThat(row(id)).containsEntry("status", "CAPTURED").containsEntry("pending_operation", null);
            assertThat(keyAttempt(key)).isEqualTo(2);
        }

        @Test
        void aCrashAfterStripeCapturedIsRecoveredOnceTheLeaseExpires() throws Exception {
            String id = createPayment(1000);
            String key = newKey();
            CRASH_AFTER_NEXT_CAPTURE.set(true);

            ResponseEntity<String> crashed = post("/payments/" + id + "/capture", key, null);

            assertThat(crashed.getStatusCode().is5xxServerError()).isTrue();
            assertThat(STRIPE.capturesApplied()).isEqualTo(1);
            assertThat(row(id)).containsEntry("status", "AUTHORIZED").containsEntry("pending_operation", "CAPTURE");
            assertThat(leaseHeld(key)).as("a crash cannot release its lease").isTrue();

            ResponseEntity<String> tooSoon = post("/payments/" + id + "/capture", key, null);
            assertThat(tooSoon.getStatusCode().value()).isEqualTo(409);
            assertThat(errorCode(tooSoon)).isEqualTo("idempotency_request_in_progress");

            awaitTrue("the lease to expire", () -> !leaseHeld(key));
            ResponseEntity<String> recovered = post("/payments/" + id + "/capture", key, null);

            assertThat(recovered.getStatusCode().value()).isEqualTo(200);
            assertThat(json(recovered).get("status").asText()).isEqualTo("CAPTURED");
            assertThat(STRIPE.capturesApplied()).as("recovery did not capture again").isEqualTo(1);
            assertThat(stripeKeysAfter(1)).containsExactly(ck(key), ck(key));
            assertThat(row(id)).containsEntry("status", "CAPTURED").containsEntry("pending_operation", null);
            assertThat(keyAttempt(key)).isEqualTo(2);
        }

        @Test
        void aRequestStripeRejectsLeavesThePaymentUntouchedAndFree() throws Exception {
            String id = createPayment(1000);
            String key = newKey();
            STRIPE.failNext(1, 400);

            ResponseEntity<String> rejected = post("/payments/" + id + "/capture", key, null);

            assertThat(rejected.getStatusCode().value()).isEqualTo(422);
            assertThat(json(rejected).get("status").asText()).isEqualTo("AUTHORIZED");
            assertThat(row(id)).containsEntry("status", "AUTHORIZED").containsEntry("pending_operation", null);
            assertThat(keyStatus(key)).isEqualTo("COMPLETED");

            int requests = STRIPE.requestCount();
            ResponseEntity<String> replay = post("/payments/" + id + "/capture", key, null);
            assertThat(replay.getStatusCode().value()).isEqualTo(422);
            assertThat(replay.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
            assertThat(STRIPE.requestCount()).as("not asked again").isEqualTo(requests);

            ResponseEntity<String> fresh = post("/payments/" + id + "/capture", newKey(), null);
            assertThat(fresh.getStatusCode().value()).as("a new key can try again").isEqualTo(200);
            assertThat(STRIPE.capturesApplied()).isEqualTo(1);
        }

        @Test
        void concurrentDuplicatesReachStripeOnce() throws Exception {
            String id = createPayment(1000);
            String key = newKey();
            STRIPE.respondAfter(400);

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/capture", key, null));

            assertThat(countWithStatus(responses, 200) + countWithStatus(responses, 409)).isEqualTo(CONCURRENCY);
            assertThat(responses.stream()
                            .filter(r -> r.getStatusCode().value() == 200 && r.getHeaders().getFirst(REPLAYED) == null)
                            .count())
                    .isEqualTo(1);
            assertThat(STRIPE.capturesApplied()).isEqualTo(1);
            assertThat(stripeKeysAfter(1)).as("one request reached Stripe").containsExactly(ck(key));
        }

        @Test
        void concurrentCapturesWithDifferentKeysCaptureOnce() throws Exception {
            String id = createPayment(1000);
            STRIPE.respondAfter(300);

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/capture", newKey(), null));

            assertThat(countWithStatus(responses, 200)).isEqualTo(1);
            assertThat(countWithStatus(responses, 409)).isEqualTo(CONCURRENCY - 1);
            assertThat(STRIPE.capturesApplied()).isEqualTo(1);
            assertThat(STRIPE.requestCount() - 1).as("the losers never reached Stripe").isEqualTo(1);
        }
    }

    @Nested
    class Refund {

        @Test
        void isSentToStripeWithTheClientsKeyAndAmount() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();

            ResponseEntity<String> r = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(json(r).get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
            assertThat(json(r).get("refundedMinor").asLong()).isEqualTo(300);
            assertThat(STRIPE.refundsCreated()).isEqualTo(1);
            assertThat(STRIPE.refundedMinorTotal()).isEqualTo(300);
            assertThat(stripeKeysAfter(2)).containsExactly(rk(key));
            assertThat(row(id)).containsEntry("pending_operation", null);
        }

        @Test
        void aTimeoutKeepsTheRefundReservedAndTheRetryRefundsExactlyOnce() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();
            STRIPE.respondAfter(2500);

            ResponseEntity<String> timedOut = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(timedOut.getStatusCode().value()).isEqualTo(503);
            assertThat(STRIPE.refundsCreated()).as("refunded at Stripe, unseen by us").isEqualTo(1);
            assertThat(row(id)).containsEntry("status", "CAPTURED")
                    .containsEntry("refunded_minor", 0L)
                    .containsEntry("pending_operation", "REFUND");

            int requestsBefore = STRIPE.requestCount();
            ResponseEntity<String> other = post("/payments/" + id + "/refund", newKey(), money(100, "USD"));
            assertThat(other.getStatusCode().value()).isEqualTo(409);
            assertThat(errorCode(other)).isEqualTo("payment_operation_in_progress");
            assertThat(STRIPE.requestCount()).isEqualTo(requestsBefore);

            STRIPE.respondAfter(0);
            ResponseEntity<String> retry = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(retry.getStatusCode().value()).isEqualTo(200);
            assertThat(json(retry).get("refundedMinor").asLong()).isEqualTo(300);
            assertThat(STRIPE.refundsCreated()).as("never a second refund").isEqualTo(1);
            assertThat(STRIPE.refundedMinorTotal()).isEqualTo(300);
            assertThat(stripeKeysAfter(2)).containsExactly(rk(key), rk(key));
            assertThat(row(id)).containsEntry("refunded_minor", 300L).containsEntry("pending_operation", null);
        }

        @Test
        void aCrashAfterStripeRefundedIsRecoveredWithoutRefundingTwice() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();
            CRASH_AFTER_NEXT_REFUND.set(true);

            ResponseEntity<String> crashed = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(crashed.getStatusCode().is5xxServerError()).isTrue();
            assertThat(STRIPE.refundsCreated()).isEqualTo(1);
            assertThat(row(id)).containsEntry("refunded_minor", 0L).containsEntry("pending_operation", "REFUND");
            assertThat(leaseHeld(key)).isTrue();

            awaitTrue("the lease to expire", () -> !leaseHeld(key));
            ResponseEntity<String> recovered = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(recovered.getStatusCode().value()).isEqualTo(200);
            assertThat(json(recovered).get("refundedMinor").asLong()).isEqualTo(300);
            assertThat(STRIPE.refundsCreated()).as("recovery did not refund again").isEqualTo(1);
            assertThat(STRIPE.refundedMinorTotal()).isEqualTo(300);
            assertThat(stripeKeysAfter(2)).containsExactly(rk(key), rk(key));
            assertThat(row(id)).containsEntry("refunded_minor", 300L).containsEntry("pending_operation", null);
        }

        @Test
        void aRequestStripeRejectsRefundsNothingAndFreesThePayment() throws Exception {
            String id = createCapturedPayment(1000);
            STRIPE.failNext(1, 400);

            ResponseEntity<String> rejected = post("/payments/" + id + "/refund", newKey(), money(300, "USD"));

            assertThat(rejected.getStatusCode().value()).isEqualTo(422);
            assertThat(row(id)).containsEntry("status", "CAPTURED")
                    .containsEntry("refunded_minor", 0L)
                    .containsEntry("pending_operation", null);

            ResponseEntity<String> fresh = post("/payments/" + id + "/refund", newKey(), money(300, "USD"));
            assertThat(fresh.getStatusCode().value()).isEqualTo(200);
            assertThat(STRIPE.refundsCreated()).isEqualTo(1);
        }

        @Test
        void aRefundThatCanNeverApplyIsNotSentToStripe() throws Exception {
            String id = createCapturedPayment(1000);
            int requests = STRIPE.requestCount();

            ResponseEntity<String> tooMuch = post("/payments/" + id + "/refund", newKey(), money(1001, "USD"));

            assertThat(tooMuch.getStatusCode().value()).isEqualTo(422);
            assertThat(errorCode(tooMuch)).isEqualTo("business_rule_violation");
            assertThat(STRIPE.requestCount()).as("Stripe never heard of it").isEqualTo(requests);
            assertThat(count("idempotency_keys")).as("and it did not consume a key").isEqualTo(2);
            assertThat(row(id)).containsEntry("pending_operation", null);
        }

        @Test
        void concurrentDuplicatesRefundOnce() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();
            STRIPE.respondAfter(400);

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/refund", key, money(300, "USD")));

            assertThat(countWithStatus(responses, 200) + countWithStatus(responses, 409)).isEqualTo(CONCURRENCY);
            assertThat(STRIPE.refundsCreated()).isEqualTo(1);
            assertThat(STRIPE.refundedMinorTotal()).isEqualTo(300);
            assertThat(row(id)).containsEntry("refunded_minor", 300L);
        }

        @Test
        void concurrentRefundsWithDifferentKeysNeverRefundMoreThanWasCaptured() throws Exception {
            String id = createCapturedPayment(1000);
            STRIPE.respondAfter(150);

            // Eight refunds of 300 against 1000: at most three can ever be valid.
            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/refund", newKey(), money(300, "USD")));

            long succeeded = countWithStatus(responses, 200);
            assertThat(succeeded).isBetween(1L, 3L);
            assertThat(succeeded + countWithStatus(responses, 409) + countWithStatus(responses, 422))
                    .as("every other caller was turned away, none failed")
                    .isEqualTo(CONCURRENCY);
            assertThat(STRIPE.refundsCreated()).isEqualTo((int) succeeded);
            assertThat(STRIPE.refundedMinorTotal()).as("money actually refunded").isEqualTo(300 * succeeded);
            assertThat(STRIPE.refundedMinorTotal()).isLessThanOrEqualTo(1000);
            assertThat(row(id)).containsEntry("refunded_minor", 300 * succeeded).containsEntry("pending_operation", null);
        }
    }

    @Test
    void aFakeBankPaymentIsCapturedAndRefundedThroughTheFakeBank() throws Exception {
        ResponseEntity<String> created = post("/payments", newKey(), createBody(2000, "EUR"));
        String id = json(created).get("id").asText();
        assertThat(json(created).get("provider").asText()).isEqualTo("fake-bank");

        ResponseEntity<String> captured = post("/payments/" + id + "/capture", newKey(), null);
        ResponseEntity<String> refunded = post("/payments/" + id + "/refund", newKey(), money(500, "EUR"));

        assertThat(json(captured).get("status").asText()).isEqualTo("CAPTURED");
        assertThat(json(refunded).get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(json(refunded).get("refundedMinor").asLong()).isEqualTo(500);
        assertThat(STRIPE.requestCount()).as("each payment goes to its own provider").isZero();
    }
}
