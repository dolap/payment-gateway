package com.paymentgateway.payment;

import java.util.UUID;

public class PaymentNotFoundException extends PaymentDomainException {

    public PaymentNotFoundException(UUID id) {
        super("Payment " + id + " not found");
    }
}
