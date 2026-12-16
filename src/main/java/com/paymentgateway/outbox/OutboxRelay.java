package com.paymentgateway.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes unpublished outbox events, oldest first, at least once.
 *
 * <ul>
 *   <li><b>One relay at a time.</b> A transaction-scoped advisory lock means that across all app instances
 *       only one relay publishes at any moment; the others return at once. That keeps publication ordered
 *       and stops two instances publishing the same row. (Alternative: {@code FOR UPDATE SKIP LOCKED},
 *       which scales out but gives up ordering.)
 *   <li><b>Failure stops the batch.</b> If publishing event N fails, N stays unpublished (attempts and the
 *       error are recorded) and nothing after it is published, so a consumer never sees a later event
 *       before an earlier one. The cost is head-of-line blocking: a permanently failing event holds the
 *       queue until it is fixed. A dead-letter policy is the usual next step.
 *   <li><b>At least once.</b> The publish and the "published" mark are not atomic: a crash between them
 *       publishes the event again. Consumers deduplicate on the event id.
 * </ul>
 *
 * The transaction (and its connection) is held while publishing; the batch size bounds how long.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /** Arbitrary constant identifying "the outbox relay" among advisory locks. */
    static final long ADVISORY_LOCK_KEY = 0x0B0C_5E1AL;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PaymentEventPublisher publisher;
    private final Clock clock;
    private final int batchSize;

    OutboxRelay(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            PaymentEventPublisher publisher,
            Clock clock,
            @Value("${gateway.outbox.relay.batch-size:100}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("gateway.outbox.relay.batch-size must be at least 1");
        }
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.publisher = publisher;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /** @return how many events were published by this call (0 if another relay is active or nothing is pending) */
    public int publishPending() {
        Integer published = tx.execute(status -> {
            Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
            if (!Boolean.TRUE.equals(locked)) {
                return 0;
            }
            List<OutboxEvent> batch = jdbc.query(
                    "SELECT id, aggregate_id, event_type, payload, created_at FROM outbox_events "
                            + "WHERE published_at IS NULL ORDER BY seq LIMIT ?",
                    (rs, i) -> new OutboxEvent(
                            rs.getObject("id", UUID.class),
                            rs.getObject("aggregate_id", UUID.class),
                            rs.getString("event_type"),
                            rs.getString("payload"),
                            rs.getTimestamp("created_at").toInstant()),
                    batchSize);
            int count = 0;
            for (OutboxEvent event : batch) {
                try {
                    publisher.publish(event);
                } catch (RuntimeException e) {
                    log.error("Publishing {} event {} failed; stopping this batch to keep order: {}",
                            event.type(), event.id(), e.toString());
                    jdbc.update("UPDATE outbox_events SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                            truncate(e.toString()), event.id());
                    break; // commit what was published so far
                }
                jdbc.update("UPDATE outbox_events SET published_at = ?, attempts = attempts + 1, last_error = NULL WHERE id = ?",
                        Timestamp.from(clock.instant()), event.id());
                count++;
            }
            return count;
        });
        return published == null ? 0 : published;
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
