package com.paymentgateway.reconciliation;

import com.paymentgateway.payment.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

/** The part of a payment reconciliation compares. */
record OurPayment(UUID id, String reference, PaymentStatus status, long amountMinor, String currency,
        long refundedMinor, boolean operationPending, Instant updatedAt) {}
