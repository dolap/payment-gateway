package com.paymentgateway.payment;

/** Base type for business-rule violations in the payment domain (as opposed to bugs). */
public class PaymentDomainException extends RuntimeException {

    public PaymentDomainException(String message) {
        super(message);
    }
}
