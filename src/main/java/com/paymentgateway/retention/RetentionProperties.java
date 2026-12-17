package com.paymentgateway.retention;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How long finished rows are kept before the cleanup job deletes them.
 *
 * @param idempotencyKeys completed idempotency keys; after this a repeated key is treated as a new request
 * @param webhookEvents applied or ignored webhook deliveries (the dedupe record). Safe to drop long before this:
 *     signatures older than the tolerance (minutes) are rejected anyway
 * @param outboxEvents published outbox events. DEAD events are never deleted: they need a human
 * @param batchSize rows deleted per statement, so a large backlog never holds a long lock
 */
@ConfigurationProperties("gateway.retention")
public record RetentionProperties(
        @DefaultValue("24h") Duration idempotencyKeys,
        @DefaultValue("30d") Duration webhookEvents,
        @DefaultValue("30d") Duration outboxEvents,
        @DefaultValue("1000") int batchSize) {

    public RetentionProperties {
        require(idempotencyKeys, "idempotency-keys");
        require(webhookEvents, "webhook-events");
        require(outboxEvents, "outbox-events");
        if (batchSize < 1) {
            throw new IllegalArgumentException("gateway.retention.batch-size must be at least 1");
        }
    }

    private static void require(Duration d, String name) {
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException("gateway.retention." + name + " must be positive");
        }
    }
}
