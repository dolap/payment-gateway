package com.paymentgateway.payment;

/** A refund that is not allowed regardless of status: zero amount, or more than was captured. */
public class InvalidRefundException extends PaymentDomainException {

    public InvalidRefundException(String message) {
        super(message);
    }
}
