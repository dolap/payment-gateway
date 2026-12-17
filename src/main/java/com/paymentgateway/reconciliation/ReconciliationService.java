package com.paymentgateway.reconciliation;

import com.paymentgateway.payment.PaymentStatus;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Compares our payments with each provider's report and records the differences. It only ever flags:
 * guessing which side is right, and changing money state on that guess, is for a person to decide.
 *
 * <p>A mismatch is stored once while it stays open, logged at ERROR when first seen, and marked resolved
 * when a later run no longer finds it. Across instances only one run happens at a time (advisory lock).
 */
@Service
@EnableConfigurationProperties(ReconciliationProperties.class)
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    static final long ADVISORY_LOCK_KEY = 0x0EC0_C11EL;

    /** @param compared how many of our payments were in the comparison; {@code newlyFlagged} are first sightings */
    public record Result(String provider, int compared, List<Mismatch> mismatches, int newlyFlagged, int resolved) {}

    private final List<ProviderReportSource> sources;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ReconciliationProperties properties;
    private final Clock clock;

    public ReconciliationService(List<ProviderReportSource> sources, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager, ReconciliationProperties properties, Clock clock) {
        this.sources = sources;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.properties = properties;
        this.clock = clock;
    }

    /** Runs every provider's reconciliation. Empty if another instance is already running. */
    public List<Result> runAll() {
        List<Result> results = new ArrayList<>();
        tx.executeWithoutResult(status -> {
            Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
            if (!Boolean.TRUE.equals(locked)) {
                return;
            }
            for (ProviderReportSource source : sources) {
                try {
                    results.add(reconcile(source));
                } catch (RuntimeException e) {
                    // Not flagged as mismatches: we do not know the provider's side. Try again next run.
                    log.error("Reconciliation of {} skipped: its report could not be read: {}", source.provider(), e.toString());
                }
            }
        });
        return results;
    }

    private Result reconcile(ProviderReportSource source) {
        Instant now = clock.instant();
        Instant from = now.minus(properties.lookback());
        Instant settledBefore = now.minus(properties.grace());
        String provider = source.provider();

        List<ReportedPayment> theirs = source.fetch(from.minus(properties.grace())); // wider: absorbs clock skew at the edge
        List<OurPayment> ours = jdbc.query(
                "SELECT id, provider_reference, status, amount_minor, currency, refunded_minor, "
                        + "pending_operation IS NOT NULL AS pending, updated_at FROM payments "
                        + "WHERE provider = ? AND provider_reference IS NOT NULL AND created_at >= ?",
                (rs, i) -> new OurPayment(rs.getObject("id", UUID.class), rs.getString("provider_reference"),
                        PaymentStatus.valueOf(rs.getString("status")), rs.getLong("amount_minor"),
                        rs.getString("currency"), rs.getLong("refunded_minor"), rs.getBoolean("pending"),
                        rs.getTimestamp("updated_at").toInstant()),
                provider, Timestamp.from(from));

        List<Mismatch> mismatches = Reconciler.compare(provider, ours, theirs, settledBefore, reference ->
                Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM payments WHERE provider = ? AND provider_reference = ?)",
                        Boolean.class, provider, reference)));

        int newly = 0;
        for (Mismatch m : mismatches) {
            int inserted = jdbc.update(
                    "INSERT INTO reconciliation_mismatches (id, provider, provider_reference, payment_id, mismatch_type, "
                            + "detail, detected_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                    UUID.randomUUID(), m.provider(), m.reference(), m.paymentId(), m.type().name(),
                    truncate(m.detail()), Timestamp.from(now));
            if (inserted == 1) {
                newly++;
                log.error("RECONCILIATION MISMATCH {} provider={} reference={} payment={}: {}",
                        m.type(), m.provider(), m.reference(), m.paymentId(), m.detail());
            }
        }
        int resolved = resolveCleared(provider, mismatches, now);
        log.info("Reconciled {}: {} payments compared, {} mismatches ({} new, {} resolved)",
                provider, ours.size(), mismatches.size(), newly, resolved);
        return new Result(provider, ours.size(), mismatches, newly, resolved);
    }

    /** Open mismatches this run did not find again are fixed (or aged out): close them. */
    private int resolveCleared(String provider, List<Mismatch> current, Instant now) {
        Set<String> stillOpen = current.stream().map(m -> m.reference() + "|" + m.type()).collect(Collectors.toSet());
        List<Object[]> open = jdbc.query(
                "SELECT id, provider_reference, mismatch_type FROM reconciliation_mismatches "
                        + "WHERE provider = ? AND resolved_at IS NULL",
                (rs, i) -> new Object[] {rs.getObject("id", UUID.class), rs.getString("provider_reference"), rs.getString("mismatch_type")},
                provider);
        int resolved = 0;
        for (Object[] row : open) {
            if (!stillOpen.contains(row[1] + "|" + row[2])) {
                jdbc.update("UPDATE reconciliation_mismatches SET resolved_at = ? WHERE id = ?", Timestamp.from(now), row[0]);
                resolved++;
            }
        }
        return resolved;
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
