package com.paymentgateway.payment;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

/** The timer itself: nobody calls the job, yet an old published event disappears. */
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
            "gateway.retention.initial-delay=100ms",
            "gateway.retention.interval=100ms"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // do not leave this timer running for other classes
class RetentionSchedulerIT extends AbstractApiIT {

    @Test
    void theScheduledJobDeletesExpiredRowsByItself() throws Exception {
        jdbc.update("INSERT INTO outbox_events (id, aggregate_id, event_type, payload, created_at, published_at) "
                + "VALUES (gen_random_uuid(), gen_random_uuid(), 'payment.created', '{}', now() - interval '40 days', now() - interval '40 days')");

        awaitTrue("old event deleted", () -> jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class) == 0);
    }
}
