package com.paymentgateway.retention;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Deletes finished rows older than their retention so the tables that grow with traffic stay small.
 *
 * <p>Only rows that are certainly finished are touched: COMPLETED idempotency keys (never IN_PROGRESS, whose
 * lease and attempt number a takeover still needs), APPLIED/IGNORED webhooks (never PARKED, which the replayer
 * still wants, or EXPIRED, which needs a human) and PUBLISHED outbox events (never pending or DEAD).
 * Deletes run in small batches, each its own transaction, so a big backlog never holds a long lock.
 */
@Service
@EnableConfigurationProperties(RetentionProperties.class)
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);

    private final JdbcTemplate jdbc;
    private final RetentionProperties properties;
    private final Clock clock;

    public RetentionService(JdbcTemplate jdbc, RetentionProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    public record Result(int idempotencyKeys, int webhookEvents, int outboxEvents) {}

    public Result cleanUp() {
        Result result = new Result(
                purge("idempotency_keys", "idempotency_key",
                        "status = 'COMPLETED' AND created_at < ?", cutoff(properties.idempotencyKeys())),
                purge("webhook_events", "provider, event_id",
                        "status IN ('APPLIED', 'IGNORED') AND processed_at < ?", cutoff(properties.webhookEvents())),
                purge("outbox_events", "id",
                        "published_at IS NOT NULL AND published_at < ?", cutoff(properties.outboxEvents())));
        if (result.idempotencyKeys() + result.webhookEvents() + result.outboxEvents() > 0) {
            log.info("Retention cleanup deleted {} idempotency keys, {} webhook events, {} outbox events",
                    result.idempotencyKeys(), result.webhookEvents(), result.outboxEvents());
        }
        return result;
    }

    private Timestamp cutoff(Duration retention) {
        return Timestamp.from(clock.instant().minus(retention));
    }

    /** Table and column names are constants in this class, never user input. */
    private int purge(String table, String key, String condition, Timestamp cutoff) {
        String sql = "DELETE FROM " + table + " WHERE (" + key + ") IN (SELECT " + key + " FROM " + table
                + " WHERE " + condition + " LIMIT ?)";
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.update(sql, cutoff, properties.batchSize()); // autocommit: one short transaction per batch
            total += deleted;
        } while (deleted == properties.batchSize());
        return total;
    }
}
