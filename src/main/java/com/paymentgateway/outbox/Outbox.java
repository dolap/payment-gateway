package com.paymentgateway.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.payment.Payment;
import com.paymentgateway.payment.PaymentEvent;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes payment events to the outbox table.
 *
 * <p>{@link Propagation#MANDATORY}: this only ever joins the transaction that changes the payment. Called
 * with no transaction open it fails instead of quietly committing an event on its own, which would
 * reintroduce the dual write the outbox exists to remove (state saved but event lost, or the reverse).
 */
@Component
public class Outbox {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    Outbox(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Records every event the payment has raised since it was last recorded. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Payment payment) {
        for (PaymentEvent event : payment.pullEvents()) {
            jdbc.update(
                    "INSERT INTO outbox_events (id, aggregate_id, event_type, payload, created_at) VALUES (?, ?, ?, ?, ?)",
                    UUID.randomUUID(),
                    event.paymentId(),
                    event.type(),
                    toJson(event),
                    java.sql.Timestamp.from(clock.instant()));
        }
    }

    private String toJson(PaymentEvent event) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", event.type());
        body.put("paymentId", event.paymentId());
        body.put("status", event.status());
        body.put("amountMinor", event.amountMinor());
        body.put("currency", event.currency());
        body.put("refundedMinor", event.refundedMinor());
        body.put("provider", event.provider());
        if (event.reason() != null) {
            body.put("reason", event.reason());
        }
        body.put("occurredAt", event.occurredAt());
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise " + event.type(), e);
        }
    }

}
