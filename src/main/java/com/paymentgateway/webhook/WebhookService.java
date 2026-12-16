package com.paymentgateway.webhook;

import com.paymentgateway.outbox.Outbox;
import com.paymentgateway.payment.Payment;
import com.paymentgateway.payment.PaymentRepository;
import com.paymentgateway.payment.PaymentStatus;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies provider events to payments.
 *
 * <p><b>Deduplication and the change commit together.</b> Recording the event id, changing the payment and
 * writing the outbox event are ONE transaction. A crash leaves either all of it or none, so a redelivery
 * after a crash is processed afresh, and a redelivery after success is recognised. The unique key on
 * (provider, event id) makes concurrent deliveries of one event safe: the loser's INSERT waits for the
 * winner, then finds the row and reports DUPLICATE.
 *
 * <p><b>Out-of-order delivery is handled by state, not by sequence numbers.</b> An event is applied only if
 * the payment's current state allows the transition; the state machine is the arbiter. A later event
 * arriving first, or an event that is stale by the time it arrives, is recognised, not guessed at:
 *
 * <ul>
 *   <li>payment not known yet (our own create has not stored the provider reference): PARKED, replayed later;
 *   <li>already past that state (captured twice, captured after a refund): IGNORED;
 *   <li>contradicts a state we are in (failed after captured, captured after failed): IGNORED and logged. We
 *       do not reverse a settled payment on a webhook's say-so; a human reconciles it.
 * </ul>
 */
@Service
@EnableConfigurationProperties(WebhookProperties.class)
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
    private static final int REPLAY_BATCH = 100;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PaymentRepository payments;
    private final Outbox outbox;
    private final Clock clock;
    private final WebhookProperties properties;

    WebhookService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            PaymentRepository payments,
            Outbox outbox,
            Clock clock,
            WebhookProperties properties) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.payments = payments;
        this.outbox = outbox;
        this.clock = clock;
        this.properties = properties;
    }

    /** Records and applies one delivery. */
    WebhookOutcome process(WebhookEvent event) {
        return tx.execute(status -> {
            int inserted = jdbc.update(
                    "INSERT INTO webhook_events (provider, event_id, event_type, payment_reference, failure_code, "
                            + "occurred_at, payload, status, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'PARKED', ?) "
                            + "ON CONFLICT (provider, event_id) DO NOTHING",
                    event.provider(), event.id(), event.type(), event.paymentReference(), event.failureCode(),
                    Timestamp.from(event.occurredAt()), event.payload(), Timestamp.from(clock.instant()));
            if (inserted == 0) {
                log.info("Duplicate {} webhook event {} ignored", event.provider(), event.id());
                return WebhookOutcome.DUPLICATE;
            }
            Decision decision = apply(event);
            finish(event, decision);
            return decision.outcome();
        });
    }

    /**
     * Retries parked events, oldest (by the provider's clock) first; expires those parked beyond the TTL.
     *
     * @return how many events were resolved (applied, ignored or expired) by this call
     */
    public int replayParked() {
        List<String[]> parked = jdbc.query(
                "SELECT provider, event_id FROM webhook_events WHERE status = 'PARKED' "
                        + "ORDER BY occurred_at, event_id LIMIT ?",
                (rs, i) -> new String[] {rs.getString("provider"), rs.getString("event_id")},
                REPLAY_BATCH);
        int resolved = 0;
        for (String[] key : parked) {
            if (Boolean.TRUE.equals(tx.execute(status -> replayOne(key[0], key[1])))) {
                resolved++;
            }
        }
        return resolved;
    }

    private boolean replayOne(String provider, String eventId) {
        // SKIP LOCKED: if another instance is replaying this very event, leave it to them.
        List<Object[]> rows = jdbc.query(
                "SELECT event_type, payment_reference, failure_code, occurred_at, payload, received_at "
                        + "FROM webhook_events WHERE provider = ? AND event_id = ? AND status = 'PARKED' "
                        + "FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Object[] {
                    new WebhookEvent(provider, eventId, rs.getString("event_type"), rs.getString("payment_reference"),
                            rs.getString("failure_code"), rs.getTimestamp("occurred_at").toInstant(), rs.getString("payload")),
                    rs.getTimestamp("received_at").toInstant()
                },
                provider, eventId);
        if (rows.isEmpty()) {
            return false;
        }
        WebhookEvent event = (WebhookEvent) rows.get(0)[0];
        Instant receivedAt = (Instant) rows.get(0)[1];
        if (receivedAt.plus(properties.parkTtl()).isBefore(clock.instant())) {
            log.error("EXPIRED: {} webhook event {} ({}) for payment reference {} was never applicable within {}",
                    provider, eventId, event.type(), event.paymentReference(), properties.parkTtl());
            finish(event, new Decision(null, "parked_longer_than_ttl"));
            return true;
        }
        Decision decision = apply(event);
        finish(event, decision);
        return decision.outcome() != WebhookOutcome.PARKED;
    }

    private Decision apply(WebhookEvent event) {
        if (!WebhookEvent.CAPTURED.equals(event.type()) && !WebhookEvent.FAILED.equals(event.type())) {
            return Decision.ignored("unsupported_event_type"); // acknowledge, or the provider resends forever
        }
        // Row lock: serialises with our own capture/refund of the same payment.
        Optional<Payment> found =
                payments.findForUpdateByProviderAndProviderReference(event.provider(), event.paymentReference());
        if (found.isEmpty()) {
            return Decision.parked("payment_not_found");
        }
        Payment payment = found.get();
        return WebhookEvent.CAPTURED.equals(event.type()) ? onCaptured(payment) : onFailed(payment, event);
    }

    private Decision onCaptured(Payment payment) {
        return switch (payment.status()) {
            case AUTHORIZED -> {
                payment.capture(clock.instant());
                outbox.record(payment);
                yield Decision.applied();
            }
            case CAPTURED, PARTIALLY_REFUNDED, REFUNDED -> Decision.ignored("already_captured");
            case CREATED, FAILED, CANCELED -> {
                log.warn("Ignoring capture webhook for payment {} which is {}", payment.id(), payment.status());
                yield Decision.ignored("payment_is_" + payment.status().name().toLowerCase());
            }
        };
    }

    private Decision onFailed(Payment payment, WebhookEvent event) {
        return switch (payment.status()) {
            case AUTHORIZED -> {
                String reason = event.failureCode() == null || event.failureCode().isBlank()
                        ? "provider_reported_failure"
                        : event.failureCode();
                payment.fail(reason, clock.instant());
                outbox.record(payment);
                yield Decision.applied();
            }
            case FAILED -> Decision.ignored("already_failed");
            case CAPTURED, PARTIALLY_REFUNDED, REFUNDED -> {
                // The failure is older than the capture we already hold (or wrong). Never un-capture money.
                log.error("DIVERGENCE: failure webhook for payment {} which is already {}", payment.id(), payment.status());
                yield Decision.ignored("payment_is_" + payment.status().name().toLowerCase());
            }
            case CREATED, CANCELED -> Decision.ignored("payment_is_" + payment.status().name().toLowerCase());
        };
    }

    private void finish(WebhookEvent event, Decision decision) {
        String status = decision.outcome() == null ? "EXPIRED" : decision.outcome() == WebhookOutcome.PARKED ? "PARKED" : decision.outcome().name();
        jdbc.update(
                "UPDATE webhook_events SET status = ?, detail = ?, processed_at = ? WHERE provider = ? AND event_id = ?",
                status,
                decision.detail(),
                "PARKED".equals(status) ? null : Timestamp.from(clock.instant()),
                event.provider(),
                event.id());
    }

    /** @param outcome null means EXPIRED */
    private record Decision(WebhookOutcome outcome, String detail) {
        static Decision applied() {
            return new Decision(WebhookOutcome.APPLIED, null);
        }

        static Decision ignored(String why) {
            return new Decision(WebhookOutcome.IGNORED, why);
        }

        static Decision parked(String why) {
            return new Decision(WebhookOutcome.PARKED, why);
        }
    }
}
