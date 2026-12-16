package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.provider.resilience.ProviderResilience;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;

/**
 * Retry and circuit breaker in the running application, over HTTP, against a fake Stripe that deduplicates
 * by Idempotency-Key and a FakeBank that fails every call.
 *
 * <p>Unlike the other API tests this context retries (3 attempts) and has a small breaker (opens after 5
 * calls at >=50% failures, and stays open for the whole test class).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "gateway.idempotency.lease-duration=30s",
            "gateway.providers.stripe.read-timeout=1s",
            "gateway.providers.fake-bank.min-latency=0ms",
            "gateway.providers.fake-bank.max-latency=0ms",
            "gateway.providers.fake-bank.failure-rate=1.0", // every FakeBank call fails
            "gateway.resilience.call-timeout=2s",
            "gateway.resilience.retry.max-attempts=3",
            "gateway.resilience.retry.initial-backoff=10ms",
            "gateway.resilience.retry.backoff-multiplier=1.0",
            "gateway.resilience.circuit-breaker.sliding-window-size=5",
            "gateway.resilience.circuit-breaker.minimum-calls=5",
            "gateway.resilience.circuit-breaker.failure-rate-threshold=50",
            "gateway.resilience.circuit-breaker.wait-duration-in-open-state=60s",
            "gateway.outbox.relay.enabled=false",
            "gateway.webhooks.replay.enabled=false"
        })
class ProviderResilienceIT extends AbstractApiIT {

    private static final String USD = createBody(1000, "USD");
    private static final String EUR = createBody(1000, "EUR");

    @Autowired
    ProviderResilience resilience;

    @BeforeEach
    void closeAllCircuits() {
        resilience.circuitBreakers().getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    private CircuitBreaker breaker(String provider) {
        return resilience.circuitBreakers().circuitBreaker(provider);
    }

    // ---------- retry ----------

    @Test
    void aTransientStripeErrorIsAbsorbedByRetryWithOneChargeAndTheSameKey() throws Exception {
        STRIPE.failNext(2, 500);
        String key = newKey();

        ResponseEntity<String> r = post("/payments", key, USD);

        assertThat(r.getStatusCode().value()).as("the client never saw the two failures").isEqualTo(201);
        assertThat(json(r).get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(STRIPE.requestKeys()).as("three attempts, one key").containsExactly(key, key, key);
        assertThat(STRIPE.chargesCreated()).isEqualTo(1);
    }

    @Test
    void aLostResponseIsRetriedAndStripeAnswersFromItsRecordSoThereIsOneCharge() throws Exception {
        STRIPE.delayNext(1, 2500); // Stripe charges, but the answer arrives after our 1s read timeout
        String key = newKey();

        ResponseEntity<String> r = post("/payments", key, USD);

        assertThat(r.getStatusCode().value()).isEqualTo(201);
        assertThat(json(r).get("providerReference").asText()).isEqualTo(STRIPE.chargeIdFor(key));
        assertThat(STRIPE.requestKeys()).containsExactly(key, key);
        assertThat(STRIPE.chargesCreated()).as("the retry did not charge again").isEqualTo(1);
    }

    @Test
    void whenEveryAttemptFailsTheClientGets503AndTheSameKeyStillWorksLater() throws Exception {
        STRIPE.failNext(3, 500);
        String key = newKey();

        ResponseEntity<String> failed = post("/payments", key, USD);

        assertThat(failed.getStatusCode().value()).isEqualTo(503);
        assertThat(json(failed).get("code").asText()).isEqualTo("provider_unavailable");
        assertThat(STRIPE.requestKeys()).as("exactly max-attempts").containsExactly(key, key, key);
        assertThat(leaseHeld(key)).isFalse();

        ResponseEntity<String> retry = post("/payments", key, USD);

        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(STRIPE.chargesCreated()).isEqualTo(1);
    }

    @Test
    void aRequestStripeRejectsIsNotRetried() throws Exception {
        STRIPE.failNext(1, 400);
        String key = newKey();

        ResponseEntity<String> r = post("/payments", key, USD);

        assertThat(json(r).get("status").asText()).isEqualTo("FAILED");
        assertThat(STRIPE.requestKeys()).as("one attempt: repeating a bad request cannot help").containsExactly(key);
    }

    @Test
    void aDeclineIsNotRetried() throws Exception {
        STRIPE.declineWith("insufficient_funds");
        String key = newKey();

        ResponseEntity<String> r = post("/payments", key, USD);

        assertThat(json(r).get("failureReason").asText()).isEqualTo("insufficient_funds");
        assertThat(STRIPE.requestKeys()).containsExactly(key);
    }

    @Test
    void aTransientErrorOnRefundIsRetriedToo() throws Exception {
        String id = createCapturedPayment(1000);
        STRIPE.failNext(1, 503);
        String key = newKey();

        ResponseEntity<String> r = post("/payments/" + id + "/refund", key, money(300, "USD"));

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(STRIPE.refundsCreated()).isEqualTo(1);
        assertThat(STRIPE.requestKeys().subList(2, STRIPE.requestCount()))
                .containsExactly("refund:" + key, "refund:" + key);
    }

    // ---------- circuit breaker ----------

    @Test
    void whenFakeBankFailsRepeatedlyTheCircuitOpensAndLaterRequestsAreRefusedWithoutCallingIt() throws Exception {
        // FakeBank does not deduplicate, so it is never retried: one provider call per request.
        for (int i = 1; i <= 5; i++) {
            ResponseEntity<String> r = post("/payments", newKey(), EUR);
            assertThat(r.getStatusCode().value()).as("request %d", i).isEqualTo(503);
            assertThat(json(r).get("code").asText()).isEqualTo("provider_unavailable");
        }
        assertThat(breaker("fake-bank").getMetrics().getNumberOfFailedCalls())
                .as("5 requests, 5 provider calls: no retries of a provider that cannot deduplicate")
                .isEqualTo(5);
        assertThat(breaker("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);

        long start = System.nanoTime();
        String key = newKey();
        ResponseEntity<String> refused = post("/payments", key, EUR);

        assertThat(refused.getStatusCode().value()).isEqualTo(503);
        assertThat(json(refused).get("code").asText()).isEqualTo("provider_unavailable");
        assertThat(breaker("fake-bank").getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(1);
        assertThat(breaker("fake-bank").getMetrics().getNumberOfFailedCalls())
                .as("the refused request never reached FakeBank")
                .isEqualTo(5);
        assertThat(leaseHeld(key)).as("and the client may retry the key later").isFalse();
        assertThat((System.nanoTime() - start) / 1_000_000).as("refused fast, in ms").isLessThan(2_000);
    }

    @Test
    void anOpenFakeBankCircuitDoesNotAffectStripePayments() throws Exception {
        for (int i = 0; i < 5; i++) {
            post("/payments", newKey(), EUR);
        }
        assertThat(breaker("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);

        ResponseEntity<String> usd = post("/payments", newKey(), USD);

        assertThat(usd.getStatusCode().value()).isEqualTo(201);
        assertThat(breaker("stripe").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void anOpenCircuitIsNotRetriedEvenForStripe() throws Exception {
        STRIPE.failNext(100, 500);
        // Request 1: 3 attempts (3 failures). Request 2: 2 more attempts open it (5 calls), then it is refused.
        post("/payments", newKey(), USD);
        post("/payments", newKey(), USD);

        assertThat(breaker("stripe").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        int reached = STRIPE.requestCount();
        assertThat(reached).as("3 + 2 attempts, then the circuit refused the 3rd").isEqualTo(5);
        long refusedBefore = breaker("stripe").getMetrics().getNumberOfNotPermittedCalls();

        ResponseEntity<String> refused = post("/payments", newKey(), USD);

        assertThat(refused.getStatusCode().value()).isEqualTo(503);
        assertThat(STRIPE.requestCount()).as("not one more request reached Stripe").isEqualTo(reached);
        assertThat(breaker("stripe").getMetrics().getNumberOfNotPermittedCalls() - refusedBefore)
                .as("this request was refused once; a retried refusal would count max-attempts (3)")
                .isEqualTo(1);
    }
}
