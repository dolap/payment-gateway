package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.retention.RetentionProperties;
import com.paymentgateway.retention.RetentionService;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The cleanup deletes old finished rows, and only those. Rows are written with explicit ages. */
class RetentionIT extends AbstractApiIT {

    @Autowired
    RetentionService retention;

    @Autowired
    Clock clock;

    // ---------- helpers ----------

    private void idempotencyKey(String key, String status, String age) {
        if (status.equals("COMPLETED")) {
            jdbc.update("INSERT INTO idempotency_keys (idempotency_key, request_hash, response_status, response_body, created_at, "
                    + "completed_at, status, attempt) VALUES (?, 'h', 201, '{}', now() - ?::interval, now() - ?::interval, 'COMPLETED', 1)",
                    key, age, age);
        } else {
            jdbc.update("INSERT INTO idempotency_keys (idempotency_key, request_hash, created_at, status, locked_until, attempt) "
                    + "VALUES (?, 'h', now() - ?::interval, 'IN_PROGRESS', now() - interval '1 hour', 1)", key, age);
        }
    }

    private void webhook(String eventId, String status, String age) {
        jdbc.update("INSERT INTO webhook_events (provider, event_id, event_type, payment_reference, occurred_at, payload, status, "
                + "received_at, processed_at) VALUES ('fake-bank', ?, 'payment.captured', 'ref', now() - ?::interval, '{}', ?, "
                + "now() - ?::interval, now() - ?::interval)", eventId, age, status, age, age);
    }

    /** state: published | pending | dead */
    private UUID outbox(String state, String age) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox_events (id, aggregate_id, event_type, payload, created_at, published_at, dead_at) "
                + "VALUES (?, ?, 'payment.created', '{}', now() - ?::interval, "
                + "CASE WHEN ? = 'published' THEN now() - ?::interval END, CASE WHEN ? = 'dead' THEN now() - ?::interval END)",
                id, UUID.randomUUID(), age, state, age, state, age);
        return id;
    }

    private int count(String table, String where) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Integer.class);
    }

    // ---------- tests ----------

    @Test
    void completedIdempotencyKeysExpireAfter24HoursButInFlightOnesNever() {
        idempotencyKey("old-done", "COMPLETED", "25 hours");
        idempotencyKey("fresh-done", "COMPLETED", "23 hours");
        idempotencyKey("old-in-flight", "IN_PROGRESS", "40 days"); // a takeover still needs its lease and attempt number

        RetentionService.Result result = retention.cleanUp();

        assertThat(result.idempotencyKeys()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT idempotency_key FROM idempotency_keys ORDER BY 1", String.class))
                .containsExactly("fresh-done", "old-in-flight");
    }

    @Test
    void appliedAndIgnoredWebhooksExpireAfter30DaysButUnfinishedOnesNever() {
        webhook("old-applied", "APPLIED", "31 days");
        webhook("old-ignored", "IGNORED", "31 days");
        webhook("fresh-applied", "APPLIED", "29 days");
        webhook("old-parked", "PARKED", "31 days"); // the replayer still wants it
        webhook("old-expired", "EXPIRED", "31 days"); // needs a human

        RetentionService.Result result = retention.cleanUp();

        assertThat(result.webhookEvents()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT event_id FROM webhook_events ORDER BY 1", String.class))
                .containsExactly("fresh-applied", "old-expired", "old-parked");
    }

    @Test
    void publishedOutboxEventsExpireAfter30DaysButPendingAndDeadOnesNever() {
        UUID oldPublished = outbox("published", "31 days");
        UUID freshPublished = outbox("published", "29 days");
        UUID oldPending = outbox("pending", "31 days"); // not delivered yet: deleting it would lose the event
        UUID oldDead = outbox("dead", "31 days"); // evidence for a human

        RetentionService.Result result = retention.cleanUp();

        assertThat(result.outboxEvents()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT id FROM outbox_events", UUID.class))
                .containsExactlyInAnyOrder(freshPublished, oldPending, oldDead)
                .doesNotContain(oldPublished);
    }

    @Test
    void aBacklogLargerThanOneBatchIsClearedBatchByBatch() {
        for (int i = 0; i < 7; i++) {
            outbox("published", "40 days");
        }
        RetentionService smallBatches = new RetentionService(
                jdbc, new RetentionProperties(Duration.ofHours(24), Duration.ofDays(30), Duration.ofDays(30), 3), clock);

        assertThat(smallBatches.cleanUp().outboxEvents()).isEqualTo(7); // 3 + 3 + 1
        assertThat(count("outbox_events", "true")).isZero();
    }

    @Test
    void aSecondRunFindsNothingLeftToDelete() {
        outbox("published", "40 days");
        retention.cleanUp();

        assertThat(retention.cleanUp()).isEqualTo(new RetentionService.Result(0, 0, 0));
    }

    @Test
    void nonsenseRetentionIsRefusedAtStartup() {
        assertThatThrownBy(() -> new RetentionProperties(Duration.ZERO, Duration.ofDays(1), Duration.ofDays(1), 10))
                .hasMessageContaining("idempotency-keys");
        assertThatThrownBy(() -> new RetentionProperties(Duration.ofDays(1), Duration.ofDays(1), Duration.ofDays(1), 0))
                .hasMessageContaining("batch-size");
    }
}
