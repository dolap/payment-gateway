package com.paymentgateway.payment;

import java.util.Currency;

public class CurrencyMismatchException extends PaymentDomainException {

    public CurrencyMismatchException(Currency expected, Currency actual) {
        super("Currency mismatch: expected " + expected + " but was " + actual);
    }
}
