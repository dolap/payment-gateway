package com.paymentgateway.payment;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

/** The timer itself: nobody calls the job, yet a mismatch gets flagged. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "gateway.idempotency.lease-duration=3s",
            "gateway.providers.stripe.read-timeout=1s",
            "gateway.providers.fake-bank.min-latency=0ms",
            "gateway.providers.fake-bank.max-latency=0ms",
            "gateway.providers.fake-bank.failure-rate=0",
            "gateway.resilience.call-timeout=2s",
            "gateway.resilience.retry.max-attempts=1",
            "gateway.resilience.circuit-breaker.sliding-window-size=1000",
            "gateway.resilience.circuit-breaker.minimum-calls=1000",
            "gateway.outbox.relay.enabled=false",
            "gateway.webhooks.replay.enabled=false",
            "gateway.reconciliation.grace=0s",
            "gateway.reconciliation.initial-delay=100ms",
            "gateway.reconciliation.interval=100ms"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // do not leave this timer running for other classes
class ReconciliationSchedulerIT extends AbstractApiIT {

    @Test
    void theScheduledJobFlagsAMismatchByItself() throws Exception {
        String id = json(post("/payments", newKey(), createBody(1000, "EUR"))).get("id").asText();
        String reference = jdbc.queryForObject("SELECT provider_reference FROM payments WHERE id = ?::uuid", String.class, id);
        ledger.remove(reference);

        // Grace is 0 here, so the timer can also catch the instant between the bank recording the payment and our
        // create storing its reference (a transient MISSING_LOCALLY). In production the grace period prevents that;
        // this test only asks for the mismatch it caused.
        awaitTrue("mismatch flagged", () -> jdbc.queryForObject(
                "SELECT count(*) FROM reconciliation_mismatches WHERE provider_reference = ? AND mismatch_type = 'MISSING_AT_PROVIDER'",
                Integer.class, reference) == 1);
    }
}
