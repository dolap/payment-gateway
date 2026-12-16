package com.paymentgateway.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * Something that happened to a payment, recorded by the aggregate itself on every state change so the
 * caller cannot forget to publish it. Drained by {@link Payment#pullEvents()} and written to the outbox
 * in the same transaction as the change.
 *
 * <p>Carries no card data or tokens: it is shipped to other systems.
 *
 * @param type stable external name, e.g. {@code payment.captured}
 * @param reason failure code for {@code payment.failed}, otherwise null
 */
public record PaymentEvent(
        String type,
        UUID paymentId,
        PaymentStatus status,
        long amountMinor,
        String currency,
        long refundedMinor,
        String provider,
        String reason,
        Instant occurredAt) {

    static String typeFor(PaymentStatus status) {
        return switch (status) {
            case CREATED -> "payment.created";
            case AUTHORIZED -> "payment.authorized";
            case CAPTURED -> "payment.captured";
            case PARTIALLY_REFUNDED, REFUNDED -> "payment.refunded";
            case FAILED -> "payment.failed";
            case CANCELED -> "payment.canceled";
        };
    }
}
