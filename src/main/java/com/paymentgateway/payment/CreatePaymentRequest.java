package com.paymentgateway.payment;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record CreatePaymentRequest(
        @Positive long amountMinor, @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency) {

    Money toMoney() {
        try {
            return Money.of(amountMinor, currency);
        } catch (IllegalArgumentException e) {
            throw new InvalidPaymentRequestException("Unsupported currency: " + currency);
        }
    }
}
