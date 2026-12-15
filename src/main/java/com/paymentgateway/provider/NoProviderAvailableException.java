package com.paymentgateway.provider;

import com.paymentgateway.payment.PaymentDomainException;

public class NoProviderAvailableException extends PaymentDomainException {

    public NoProviderAvailableException(String message) {
        super(message);
    }
}
