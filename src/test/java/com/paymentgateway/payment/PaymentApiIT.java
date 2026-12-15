package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.testsupport.PostgresContainerSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/** End-to-end over real HTTP and real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentApiIT extends PostgresContainerSupport {

    private static final String REPLAYED = "Idempotent-Replayed";
    private static final int CONCURRENCY = 8;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper mapper;

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE payments, idempotency_keys");
    }

    // ---------- helpers ----------

    private ResponseEntity<String> post(String path, String key, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        if (jsonBody != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(jsonBody, headers), String.class);
    }

    private static String money(long amountMinor, String currency) {
        return "{\"amountMinor\":" + amountMinor + ",\"currency\":\"" + currency + "\"}";
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private JsonNode json(ResponseEntity<String> response) throws Exception {
        return mapper.readTree(response.getBody());
    }

    private String createPayment(long amountMinor) throws Exception {
        ResponseEntity<String> r = post("/payments", newKey(), money(amountMinor, "USD"));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        return json(r).get("id").asText();
    }

    private String createCapturedPayment(long amountMinor) throws Exception {
        String id = createPayment(amountMinor);
        assertThat(post("/payments/" + id + "/capture", newKey(), null).getStatusCode().value())
                .isEqualTo(200);
        return id;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private List<ResponseEntity<String>> concurrently(int n, IntFunction<ResponseEntity<String>> call)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            var ready = new CountDownLatch(n);
            var go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.apply(index);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown(); // release every request at the same instant
            List<ResponseEntity<String>> results = new ArrayList<>();
            for (var f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- endpoints ----------

    @Nested
    class Endpoints {

        @Test
        void createReturns201WithTheNewPayment() throws Exception {
            ResponseEntity<String> r = post("/payments", newKey(), money(1050, "EUR"));

            assertThat(r.getStatusCode().value()).isEqualTo(201);
            JsonNode body = json(r);
            assertThat(UUID.fromString(body.get("id").asText())).isNotNull();
            // Until a provider exists, create authorizes immediately (see PaymentService.create).
            assertThat(body.get("status").asText()).isEqualTo("AUTHORIZED");
            assertThat(body.get("amountMinor").asLong()).isEqualTo(1050);
            assertThat(body.get("currency").asText()).isEqualTo("EUR");
            assertThat(body.get("refundedMinor").asLong()).isZero();
            assertThat(r.getHeaders().getFirst(REPLAYED)).isNull();
        }

        @Test
        void getReturnsThePaymentWithoutNeedingAKey() throws Exception {
            String id = createPayment(1000);

            ResponseEntity<String> r = rest.getForEntity("/payments/" + id, String.class);

            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(json(r).get("id").asText()).isEqualTo(id);
        }

        @Test
        void getUnknownPaymentIs404() throws Exception {
            ResponseEntity<String> r = rest.getForEntity("/payments/" + UUID.randomUUID(), String.class);

            assertThat(r.getStatusCode().value()).isEqualTo(404);
            assertThat(json(r).get("code").asText()).isEqualTo("payment_not_found");
        }

        @Test
        void aMalformedPaymentIdIs400() {
            assertThat(rest.getForEntity("/payments/not-a-uuid", String.class).getStatusCode().value())
                    .isEqualTo(400);
        }

        @Test
        void captureMovesTheAuthorizedPaymentToCaptured() throws Exception {
            String id = createPayment(1000);

            ResponseEntity<String> r = post("/payments/" + id + "/capture", newKey(), null);

            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(json(r).get("status").asText()).isEqualTo("CAPTURED");
        }

        @Test
        void capturingAnUnknownPaymentIs404() {
            ResponseEntity<String> r = post("/payments/" + UUID.randomUUID() + "/capture", newKey(), null);

            assertThat(r.getStatusCode().value()).isEqualTo(404);
        }

        @Test
        void capturingTwiceWithDifferentKeysIsAnInvalidTransition() throws Exception {
            String id = createCapturedPayment(1000);

            ResponseEntity<String> r = post("/payments/" + id + "/capture", newKey(), null);

            assertThat(r.getStatusCode().value()).isEqualTo(409);
            assertThat(json(r).get("code").asText()).isEqualTo("invalid_state_transition");
        }

        @Test
        void partialThenFullRefundWalksTheStatusToRefunded() throws Exception {
            String id = createCapturedPayment(1000);

            JsonNode partial = json(post("/payments/" + id + "/refund", newKey(), money(300, "USD")));
            assertThat(partial.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
            assertThat(partial.get("refundedMinor").asLong()).isEqualTo(300);

            JsonNode rest = json(post("/payments/" + id + "/refund", newKey(), money(700, "USD")));
            assertThat(rest.get("status").asText()).isEqualTo("REFUNDED");
            assertThat(rest.get("refundedMinor").asLong()).isEqualTo(1000);
        }

        @Test
        void refundingMoreThanRemainsIs422() throws Exception {
            String id = createCapturedPayment(1000);

            ResponseEntity<String> r = post("/payments/" + id + "/refund", newKey(), money(1001, "USD"));

            assertThat(r.getStatusCode().value()).isEqualTo(422);
            assertThat(json(r).get("code").asText()).isEqualTo("business_rule_violation");
        }

        @Test
        void refundInTheWrongCurrencyIs422() throws Exception {
            String id = createCapturedPayment(1000);

            assertThat(post("/payments/" + id + "/refund", newKey(), money(100, "EUR"))
                            .getStatusCode()
                            .value())
                    .isEqualTo(422);
        }

        @Test
        void refundingBeforeCaptureIsAnInvalidTransition() throws Exception {
            String id = createPayment(1000);

            assertThat(post("/payments/" + id + "/refund", newKey(), money(100, "USD"))
                            .getStatusCode()
                            .value())
                    .isEqualTo(409);
        }
    }

    // ---------- Idempotency-Key contract ----------

    @Nested
    class IdempotencyContract {

        @Test
        void duplicateRequestReturnsTheIdenticalResponseAndDoesNotRepeatTheWork() {
            String key = newKey();

            ResponseEntity<String> first = post("/payments", key, money(1000, "USD"));
            ResponseEntity<String> second = post("/payments", key, money(1000, "USD"));

            assertThat(first.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getBody()).isEqualTo(first.getBody()); // same payment id, timestamps, everything
            assertThat(first.getHeaders().getFirst(REPLAYED)).isNull();
            assertThat(second.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
            assertThat(count("payments")).isEqualTo(1);
            assertThat(count("idempotency_keys")).isEqualTo(1);
        }

        @Test
        void fieldOrderAndWhitespaceDoNotMakeItADifferentRequest() {
            String key = newKey();

            ResponseEntity<String> first = post("/payments", key, "{\"amountMinor\":1000,\"currency\":\"USD\"}");
            ResponseEntity<String> second =
                    post("/payments", key, "{ \"currency\" : \"USD\",\n  \"amountMinor\" : 1000 }");

            assertThat(second.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getBody()).isEqualTo(first.getBody());
            assertThat(count("payments")).isEqualTo(1);
        }

        @Test
        void sameKeyWithADifferentBodyIs409AndCreatesNothing() throws Exception {
            String key = newKey();
            ResponseEntity<String> first = post("/payments", key, money(1000, "USD"));

            ResponseEntity<String> second = post("/payments", key, money(2000, "USD"));

            assertThat(second.getStatusCode().value()).isEqualTo(409);
            assertThat(json(second).get("code").asText()).isEqualTo("idempotency_key_reuse");
            assertThat(count("payments")).isEqualTo(1);
            // The original request is still replayable afterwards.
            ResponseEntity<String> replay = post("/payments", key, money(1000, "USD"));
            assertThat(replay.getBody()).isEqualTo(first.getBody());
        }

        @Test
        void sameKeyWithADifferentCurrencyIs409() {
            String key = newKey();
            post("/payments", key, money(1000, "USD"));

            assertThat(post("/payments", key, money(1000, "EUR")).getStatusCode().value())
                    .isEqualTo(409);
        }

        @Test
        void sameKeyOnADifferentEndpointIs409() throws Exception {
            String key = newKey();
            String id = json(post("/payments", key, money(1000, "USD"))).get("id").asText();

            ResponseEntity<String> r = post("/payments/" + id + "/capture", key, null);

            assertThat(r.getStatusCode().value()).isEqualTo(409);
            assertThat(json(r).get("code").asText()).isEqualTo("idempotency_key_reuse");
        }

        @Test
        void sameKeyForADifferentPaymentIs409() throws Exception {
            String a = createPayment(1000);
            String b = createPayment(1000);
            String key = newKey();
            assertThat(post("/payments/" + a + "/capture", key, null).getStatusCode().value())
                    .isEqualTo(200);

            assertThat(post("/payments/" + b + "/capture", key, null).getStatusCode().value())
                    .isEqualTo(409);
        }

        @Test
        void aReplayedCaptureReturnsTheOriginalResponse() throws Exception {
            String id = createPayment(1000);
            String key = newKey();

            ResponseEntity<String> first = post("/payments/" + id + "/capture", key, null);
            ResponseEntity<String> second = post("/payments/" + id + "/capture", key, null);

            assertThat(second.getStatusCode().value()).isEqualTo(200);
            assertThat(second.getBody()).isEqualTo(first.getBody());
            assertThat(second.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        }

        @Test
        void aReplayedRefundIsNotAppliedTwice() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();

            post("/payments/" + id + "/refund", key, money(300, "USD"));
            ResponseEntity<String> replay = post("/payments/" + id + "/refund", key, money(300, "USD"));

            assertThat(json(replay).get("refundedMinor").asLong()).isEqualTo(300);
            JsonNode current = json(rest.getForEntity("/payments/" + id, String.class));
            assertThat(current.get("refundedMinor").asLong()).isEqualTo(300);
        }

        @Test
        void aReplayIsServedEvenAfterThePaymentMovedOn() throws Exception {
            String id = createPayment(1000);
            String key = newKey();
            ResponseEntity<String> capture = post("/payments/" + id + "/capture", key, null);
            post("/payments/" + id + "/refund", newKey(), money(1000, "USD")); // now REFUNDED

            ResponseEntity<String> replay = post("/payments/" + id + "/capture", key, null);

            assertThat(replay.getStatusCode().value()).isEqualTo(200);
            assertThat(replay.getBody()).isEqualTo(capture.getBody()); // the answer at the time, not today's state
        }

        @Test
        void aFailedRequestDoesNotConsumeTheKey() throws Exception {
            String id = createPayment(1000);
            String key = newKey();

            // Refund before capture fails with 409 ...
            assertThat(post("/payments/" + id + "/refund", key, money(100, "USD"))
                            .getStatusCode()
                            .value())
                    .isEqualTo(409);
            assertThat(count("idempotency_keys")).isEqualTo(1); // only the create's key

            // ... so once the payment is captured, the same key and body can succeed.
            post("/payments/" + id + "/capture", newKey(), null);
            ResponseEntity<String> retry = post("/payments/" + id + "/refund", key, money(100, "USD"));
            assertThat(retry.getStatusCode().value()).isEqualTo(200);
            assertThat(retry.getHeaders().getFirst(REPLAYED)).isNull();
        }

        @Test
        void everyMutatingEndpointRequiresAKey() throws Exception {
            String id = createPayment(1000);
            int paymentsBefore = count("payments");

            assertThat(post("/payments", null, money(1000, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments/" + id + "/capture", null, null).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments/" + id + "/refund", null, money(100, "USD"))
                            .getStatusCode()
                            .value())
                    .isEqualTo(400);

            assertThat(count("payments")).isEqualTo(paymentsBefore);
        }

        @Test
        void blankOrOversizedKeysAreRejected() {
            assertThat(post("/payments", "   ", money(1000, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", "k".repeat(256), money(1000, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", "k".repeat(255), money(1000, "USD")).getStatusCode().value())
                    .isEqualTo(201);
        }

        @Test
        void invalidRequestsAreRejectedBeforeTheKeyIsClaimed() {
            assertThat(post("/payments", newKey(), money(0, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), money(-5, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), money(100, "usd")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), money(100, "ZZZ")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), "{not json").getStatusCode().value())
                    .isEqualTo(400);

            assertThat(count("idempotency_keys")).isZero();
            assertThat(count("payments")).isZero();
        }
    }

    // ---------- concurrency ----------

    @Nested
    class Concurrency {

        @Test
        void concurrentDuplicateCreatesRunExactlyOnce() throws Exception {
            String key = newKey();

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments", key, money(1000, "USD")));

            assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(201));
            assertThat(responses.stream().map(ResponseEntity::getBody).distinct())
                    .as("every caller gets the very same response").hasSize(1);
            assertThat(responses.stream()
                            .filter(r -> r.getHeaders().getFirst(REPLAYED) == null)
                            .count())
                    .as("exactly one request executed; the rest were replays")
                    .isEqualTo(1);
            assertThat(count("payments")).isEqualTo(1);
            assertThat(count("idempotency_keys")).isEqualTo(1);
        }

        @Test
        void concurrentDuplicateRefundsAreAppliedExactlyOnce() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/refund", key, money(100, "USD")));

            assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(200));
            assertThat(responses.stream().map(ResponseEntity::getBody).distinct()).hasSize(1);
            long refunded = jdbc.queryForObject("SELECT refunded_minor FROM payments WHERE id = ?::uuid", Long.class, id);
            assertThat(refunded).as("refunded once, not %d times", CONCURRENCY).isEqualTo(100);
        }

        @Test
        void concurrentRequestsReusingOneKeyWithDifferentBodiesLetExactlyOneWin() throws Exception {
            String key = newKey();

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments", key, money(1000 + i, "USD")));

            assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 201).count())
                    .isEqualTo(1);
            assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 409).count())
                    .isEqualTo(CONCURRENCY - 1);
            assertThat(count("payments")).isEqualTo(1);
        }

        @Test
        void concurrentCapturesWithDifferentKeysCaptureExactlyOnce() throws Exception {
            String id = createPayment(1000);

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/capture", newKey(), null));

            assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200).count())
                    .as("one capture wins").isEqualTo(1);
            assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 409).count())
                    .as("the others see CAPTURED and are rejected, not applied twice")
                    .isEqualTo(CONCURRENCY - 1);
        }

        @Test
        void concurrentDistinctKeysCreateDistinctPayments() throws Exception {
            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments", newKey(), money(1000, "USD")));

            assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(201));
            assertThat(count("payments")).isEqualTo(CONCURRENCY);
            assertThat(count("idempotency_keys")).isEqualTo(CONCURRENCY);
        }
    }
}
