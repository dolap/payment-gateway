package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/** The REST API and the Idempotency-Key contract, end to end. Provider failure modes: see PaymentCreateResilienceIT. */
class PaymentApiIT extends AbstractApiIT {

    // ---------- endpoints ----------

    @Nested
    class Endpoints {

        @Test
        void createRoutesUsdToStripeAndForwardsTheClientsIdempotencyKey() throws Exception {
            String key = newKey();

            ResponseEntity<String> r = post("/payments", key, createBody(1050, "USD"));

            assertThat(r.getStatusCode().value()).isEqualTo(201);
            JsonNode body = json(r);
            assertThat(UUID.fromString(body.get("id").asText())).isNotNull();
            assertThat(body.get("status").asText()).isEqualTo("AUTHORIZED");
            assertThat(body.get("amountMinor").asLong()).isEqualTo(1050);
            assertThat(body.get("currency").asText()).isEqualTo("USD");
            assertThat(body.get("refundedMinor").asLong()).isZero();
            assertThat(body.get("provider").asText()).isEqualTo("stripe");
            assertThat(body.get("providerReference").asText()).isEqualTo(STRIPE.chargeIdFor(key));
            assertThat(r.getHeaders().getFirst(REPLAYED)).isNull();
            assertThat(STRIPE.requestKeys()).as("Stripe received our key").containsExactly(key);
        }

        @Test
        void createRoutesEurToTheFakeBankByTheConfiguredRules() throws Exception {
            ResponseEntity<String> r = post("/payments", newKey(), createBody(1050, "EUR"));

            assertThat(r.getStatusCode().value()).isEqualTo(201);
            JsonNode body = json(r);
            assertThat(body.get("status").asText()).isEqualTo("AUTHORIZED");
            assertThat(body.get("provider").asText()).isEqualTo("fake-bank");
            assertThat(body.get("providerReference").asText()).startsWith("fb_");
            assertThat(STRIPE.requestCount()).as("Stripe was not involved").isZero();
        }

        @Test
        void thePaymentMethodTokenIsNeverStoredOrReturned() throws Exception {
            ResponseEntity<String> r = post("/payments", newKey(), createBody(1000, "USD"));

            assertThat(r.getBody()).doesNotContain("pm_card_visa");
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM idempotency_keys WHERE response_body LIKE '%pm_card_visa%'",
                            Integer.class))
                    .isZero();
        }

        @Test
        void getReturnsThePaymentWithoutNeedingAKey() throws Exception {
            String id = createPayment(1000);

            ResponseEntity<String> r = rest.getForEntity("/payments/" + id, String.class);

            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(json(r).get("id").asText()).isEqualTo(id);
            assertThat(json(r).get("provider").asText()).isEqualTo("stripe");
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
            assertThat(post("/payments/" + UUID.randomUUID() + "/capture", newKey(), null)
                            .getStatusCode()
                            .value())
                    .isEqualTo(404);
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
        void duplicateRequestReturnsTheIdenticalResponseAndNeverCallsTheProviderAgain() {
            String key = newKey();

            ResponseEntity<String> first = post("/payments", key, createBody(1000, "USD"));
            ResponseEntity<String> second = post("/payments", key, createBody(1000, "USD"));

            assertThat(first.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getBody()).isEqualTo(first.getBody()); // same payment id, reference, timestamps
            assertThat(first.getHeaders().getFirst(REPLAYED)).isNull();
            assertThat(second.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
            assertThat(count("payments")).isEqualTo(1);
            assertThat(count("idempotency_keys")).isEqualTo(1);
            assertThat(STRIPE.requestCount()).as("the replay did not reach Stripe").isEqualTo(1);
            assertThat(STRIPE.chargesCreated()).isEqualTo(1);
        }

        @Test
        void fieldOrderAndWhitespaceDoNotMakeItADifferentRequest() {
            String key = newKey();

            ResponseEntity<String> first = post(
                    "/payments", key, "{\"amountMinor\":1000,\"currency\":\"USD\",\"paymentMethodToken\":\"pm_card_visa\"}");
            ResponseEntity<String> second = post(
                    "/payments",
                    key,
                    "{ \"paymentMethodToken\" : \"pm_card_visa\",\n \"currency\" : \"USD\", \"amountMinor\" : 1000 }");

            assertThat(second.getStatusCode().value()).isEqualTo(201);
            assertThat(second.getBody()).isEqualTo(first.getBody());
            assertThat(count("payments")).isEqualTo(1);
        }

        @Test
        void sameKeyWithADifferentBodyIs409AndCreatesNothing() throws Exception {
            String key = newKey();
            ResponseEntity<String> first = post("/payments", key, createBody(1000, "USD"));

            ResponseEntity<String> second = post("/payments", key, createBody(2000, "USD"));

            assertThat(second.getStatusCode().value()).isEqualTo(409);
            assertThat(json(second).get("code").asText()).isEqualTo("idempotency_key_reuse");
            assertThat(count("payments")).isEqualTo(1);
            assertThat(STRIPE.requestCount()).isEqualTo(1);
            assertThat(post("/payments", key, createBody(1000, "USD")).getBody()).isEqualTo(first.getBody());
        }

        @Test
        void sameKeyWithADifferentCurrencyOrTokenIs409() {
            String key = newKey();
            post("/payments", key, createBody(1000, "USD"));

            assertThat(post("/payments", key, createBody(1000, "EUR")).getStatusCode().value())
                    .isEqualTo(409);
            assertThat(post(
                                    "/payments",
                                    key,
                                    "{\"amountMinor\":1000,\"currency\":\"USD\",\"paymentMethodToken\":\"pm_other\"}")
                            .getStatusCode()
                            .value())
                    .isEqualTo(409);
        }

        @Test
        void sameKeyOnADifferentEndpointIs409() throws Exception {
            String key = newKey();
            String id = json(post("/payments", key, createBody(1000, "USD"))).get("id").asText();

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
            assertThat(json(rest.getForEntity("/payments/" + id, String.class)).get("refundedMinor").asLong())
                    .isEqualTo(300);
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

            // ... and the failed attempt left no lease behind, so the same key and body can succeed once the
            // payment is captured, immediately.
            post("/payments/" + id + "/capture", newKey(), null);
            ResponseEntity<String> retry = post("/payments/" + id + "/refund", key, money(100, "USD"));
            assertThat(retry.getStatusCode().value()).isEqualTo(200);
            assertThat(retry.getHeaders().getFirst(REPLAYED)).isNull();
        }

        @Test
        void everyMutatingEndpointRequiresAKey() throws Exception {
            String id = createPayment(1000);
            int paymentsBefore = count("payments");

            assertThat(post("/payments", null, createBody(1000, "USD")).getStatusCode().value())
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
        void aMissingKeyHasTheSameStableErrorCodeAsEveryOtherError() throws Exception {
            ResponseEntity<String> r = post("/payments", null, createBody(1000, "USD"));

            assertThat(r.getStatusCode().value()).isEqualTo(400);
            assertThat(json(r).get("code").asText()).isEqualTo("invalid_request");
        }

        @Test
        void blankOrOversizedKeysAreRejected() {
            assertThat(post("/payments", "   ", createBody(1000, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", "k".repeat(256), createBody(1000, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", "k".repeat(255), createBody(1000, "USD")).getStatusCode().value())
                    .isEqualTo(201);
        }

        @Test
        void invalidRequestsAreRejectedBeforeTheKeyIsClaimed() {
            assertThat(post("/payments", newKey(), createBody(0, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), createBody(-5, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), createBody(100, "usd")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), createBody(100, "ZZZ")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), "{not json").getStatusCode().value())
                    .isEqualTo(400);
            // the payment method token is mandatory
            assertThat(post("/payments", newKey(), money(100, "USD")).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(post("/payments", newKey(), "{\"amountMinor\":100,\"currency\":\"USD\",\"paymentMethodToken\":\" \"}")
                            .getStatusCode()
                            .value())
                    .isEqualTo(400);

            assertThat(count("idempotency_keys")).isZero();
            assertThat(count("payments")).isZero();
            assertThat(STRIPE.requestCount()).isZero();
        }
    }

    // ---------- concurrency (provider-free operations and key handling) ----------

    @Nested
    class Concurrency {

        @Test
        void concurrentDuplicateRefundsAreAppliedExactlyOnce() throws Exception {
            String id = createCapturedPayment(1000);
            String key = newKey();

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/refund", key, money(100, "USD")));

            // Duplicates that arrive while the first is running are told to retry (409), not queued.
            assertThat(countWithStatus(responses, 200) + countWithStatus(responses, 409))
                    .as("nothing but 200s and 409s").isEqualTo(CONCURRENCY);
            assertThat(responses.stream()
                            .filter(r -> r.getStatusCode().value() == 200 && r.getHeaders().getFirst(REPLAYED) == null)
                            .count())
                    .as("exactly one request did the work").isEqualTo(1);
            assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200).map(ResponseEntity::getBody).distinct())
                    .hasSize(1);
            long refunded = jdbc.queryForObject("SELECT refunded_minor FROM payments WHERE id = ?::uuid", Long.class, id);
            assertThat(refunded).as("refunded once, not %d times", CONCURRENCY).isEqualTo(100);
        }

        @Test
        void concurrentRequestsReusingOneKeyWithDifferentBodiesLetExactlyOneWin() throws Exception {
            String key = newKey();

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments", key, createBody(1000 + i, "USD")));

            assertThat(countWithStatus(responses, 201)).isEqualTo(1);
            assertThat(countWithStatus(responses, 409)).isEqualTo(CONCURRENCY - 1);
            assertThat(count("payments")).isEqualTo(1);
            assertThat(STRIPE.chargesCreated()).isEqualTo(1);
        }

        @Test
        void concurrentCapturesWithDifferentKeysCaptureExactlyOnce() throws Exception {
            String id = createPayment(1000);

            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments/" + id + "/capture", newKey(), null));

            assertThat(countWithStatus(responses, 200)).as("one capture wins").isEqualTo(1);
            assertThat(countWithStatus(responses, 409))
                    .as("the others see CAPTURED and are rejected, not applied twice")
                    .isEqualTo(CONCURRENCY - 1);
        }

        @Test
        void concurrentDistinctKeysCreateDistinctPaymentsAndOneChargeEach() throws Exception {
            List<ResponseEntity<String>> responses =
                    concurrently(CONCURRENCY, i -> post("/payments", newKey(), createBody(1000, "USD")));

            assertThat(countWithStatus(responses, 201)).isEqualTo(CONCURRENCY);
            assertThat(count("payments")).isEqualTo(CONCURRENCY);
            assertThat(count("idempotency_keys")).isEqualTo(CONCURRENCY);
            assertThat(STRIPE.chargesCreated()).isEqualTo(CONCURRENCY);
        }
    }
}
