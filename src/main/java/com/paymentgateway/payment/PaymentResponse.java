package com.paymentgateway.payment;

import java.time.Instant;
import java.util.UUID;

public record PaymentResponse(
        UUID id,
        PaymentStatus status,
        long amountMinor,
        String currency,
        long refundedMinor,
        String failureReason,
        String provider,
        String providerReference,
        Instant createdAt,
        Instant updatedAt) {

    static PaymentResponse from(Payment p) {
        return new PaymentResponse(
                p.id(),
                p.status(),
                p.amount().minorUnits(),
                p.amount().currency().getCurrencyCode(),
                p.refundedAmount().minorUnits(),
                p.failureReason(),
                p.provider(),
                p.providerReference(),
                p.createdAt(),
                p.updatedAt());
    }
}
