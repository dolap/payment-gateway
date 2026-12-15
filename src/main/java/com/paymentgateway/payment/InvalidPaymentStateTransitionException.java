package com.paymentgateway.payment;

import java.util.UUID;

public class InvalidPaymentStateTransitionException extends PaymentDomainException {

    private final UUID paymentId;
    private final PaymentStatus from;
    private final PaymentStatus to;

    public InvalidPaymentStateTransitionException(UUID paymentId, PaymentStatus from, PaymentStatus to) {
        super("Payment " + paymentId + " cannot transition from " + from + " to " + to);
        this.paymentId = paymentId;
        this.from = from;
        this.to = to;
    }

    public UUID paymentId() {
        return paymentId;
    }

    public PaymentStatus from() {
        return from;
    }

    public PaymentStatus to() {
        return to;
    }
}
