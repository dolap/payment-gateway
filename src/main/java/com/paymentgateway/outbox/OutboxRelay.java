package com.paymentgateway.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes pending outbox events, oldest first, at least once.
 *
 * <ul>
 *   <li><b>One relay at a time.</b> A transaction-scoped advisory lock means that across all app instances
 *       only one relay publishes at any moment; the others return at once. That keeps publication ordered
 *       and stops two instances publishing the same row. (Alternative: {@code FOR UPDATE SKIP LOCKED},
 *       which scales out but gives up ordering.)
 *   <li><b>A failing event does not block the queue.</b> A failure records the error and schedules the next
 *       attempt with exponential backoff; the relay moves on to the other payments' events. After
 *       {@code max-attempts} the event is marked DEAD, logged at ERROR, and skipped from then on. It stays in
 *       the table for a human to inspect and re-drive (clear {@code dead_at} to retry it).
 *   <li><b>Order within one payment is kept while an event is retrying.</b> Later events of the same payment
 *       wait behind it, so a consumer never sees "captured" before "authorized". Order across payments is
 *       not promised. The cost: when an event goes DEAD, later events of that payment are published without
 *       it, so consumers must not assume a gap-free stream (events carry the full resulting state).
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

    /**
     * Pending events that are due, except those queued behind an earlier event of the same payment that is
     * still backing off.
     */
    private static final String DUE_EVENTS = """
            SELECT e.id, e.aggregate_id, e.event_type, e.payload, e.created_at, e.attempts
            FROM outbox_events e
            WHERE e.published_at IS NULL AND e.dead_at IS NULL
              AND (e.next_attempt_at IS NULL OR e.next_attempt_at <= ?)
              AND NOT EXISTS (
                    SELECT 1 FROM outbox_events earlier
                    WHERE earlier.aggregate_id = e.aggregate_id AND earlier.seq < e.seq
                      AND earlier.published_at IS NULL AND earlier.dead_at IS NULL
                      AND earlier.next_attempt_at > ?)
            ORDER BY e.seq LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PaymentEventPublisher publisher;
    private final Clock clock;
    private final int batchSize;
    private final int maxAttempts;
    private final Duration initialBackoff;
    private final Duration maxBackoff;

    OutboxRelay(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            PaymentEventPublisher publisher,
            Clock clock,
            @Value("${gateway.outbox.relay.batch-size:100}") int batchSize,
            @Value("${gateway.outbox.relay.max-attempts:10}") int maxAttempts,
            @Value("${gateway.outbox.relay.initial-backoff:5s}") Duration initialBackoff,
            @Value("${gateway.outbox.relay.max-backoff:5m}") Duration maxBackoff) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("gateway.outbox.relay.batch-size must be at least 1");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("gateway.outbox.relay.max-attempts must be at least 1");
        }
        if (initialBackoff.isNegative() || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException(
                    "gateway.outbox.relay: initial-backoff must not be negative and max-backoff must be at least initial-backoff");
        }
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.publisher = publisher;
        this.clock = clock;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
    }

    /** @return how many events were published by this call (0 if another relay is active or nothing is due) */
    public int publishPending() {
        Integer published = tx.execute(status -> {
            Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
            if (!Boolean.TRUE.equals(locked)) {
                return 0;
            }
            Instant now = clock.instant();
            Timestamp nowTs = Timestamp.from(now);
            List<Due> batch = jdbc.query(
                    DUE_EVENTS,
                    (rs, i) -> new Due(
                            new OutboxEvent(
                                    rs.getObject("id", UUID.class),
                                    rs.getObject("aggregate_id", UUID.class),
                                    rs.getString("event_type"),
                                    rs.getString("payload"),
                                    rs.getTimestamp("created_at").toInstant()),
                            rs.getInt("attempts")),
                    nowTs, nowTs, batchSize);
            int count = 0;
            Set<UUID> failedThisRun = new HashSet<>(); // later events of these payments wait behind the failure
            for (Due due : batch) {
                OutboxEvent event = due.event();
                if (failedThisRun.contains(event.aggregateId())) {
                    continue;
                }
                try {
                    publisher.publish(event);
                } catch (RuntimeException e) {
                    failedThisRun.add(event.aggregateId());
                    recordFailure(event, due.attempts() + 1, now, e);
                    continue;
                }
                jdbc.update("UPDATE outbox_events SET published_at = ?, attempts = attempts + 1, "
                                + "last_error = NULL, next_attempt_at = NULL WHERE id = ?",
                        nowTs, event.id());
                count++;
            }
            return count;
        });
        return published == null ? 0 : published;
    }

    private void recordFailure(OutboxEvent event, int attempts, Instant now, RuntimeException e) {
        String error = truncate(e.toString());
        if (attempts >= maxAttempts) {
            jdbc.update("UPDATE outbox_events SET attempts = ?, last_error = ?, dead_at = ?, next_attempt_at = NULL WHERE id = ?",
                    attempts, error, Timestamp.from(now), event.id());
            log.error("Outbox event {} ({}) for payment {} is DEAD after {} attempts and will no longer be retried: {}",
                    event.id(), event.type(), event.aggregateId(), attempts, error);
            return;
        }
        Duration backoff = backoffFor(attempts);
        jdbc.update("UPDATE outbox_events SET attempts = ?, last_error = ?, next_attempt_at = ? WHERE id = ?",
                attempts, error, Timestamp.from(now.plus(backoff)), event.id());
        log.warn("Publishing {} event {} failed (attempt {} of {}); retrying in {}: {}",
                event.type(), event.id(), attempts, maxAttempts, backoff, error);
    }

    /** initial * 2^(attempts-1), capped at the maximum. */
    Duration backoffFor(int attempts) {
        long millis = initialBackoff.toMillis();
        for (int i = 1; i < attempts && millis < maxBackoff.toMillis(); i++) {
            millis *= 2;
        }
        return Duration.ofMillis(Math.min(millis, maxBackoff.toMillis()));
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    private record Due(OutboxEvent event, int attempts) {}
}
