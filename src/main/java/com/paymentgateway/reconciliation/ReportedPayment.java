package com.paymentgateway.reconciliation;

import java.time.Instant;

/** One payment as the provider's own report states it. */
public record ReportedPayment(
        String reference,
        Status status,
        long amountMinor,
        String currency,
        long refundedMinor,
        Instant createdAt,
        Instant updatedAt) {

    /** The provider's view of the money. Refunds are an amount on a CAPTURED payment, as at most providers. */
    public enum Status { AUTHORIZED, CAPTURED, CANCELED, FAILED }
}
