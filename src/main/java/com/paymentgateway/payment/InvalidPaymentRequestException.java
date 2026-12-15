package com.paymentgateway.payment;

/** The request is well-formed JSON but describes something impossible (e.g. an unknown currency). */
public class InvalidPaymentRequestException extends PaymentDomainException {

    public InvalidPaymentRequestException(String message) {
        super(message);
    }
}
