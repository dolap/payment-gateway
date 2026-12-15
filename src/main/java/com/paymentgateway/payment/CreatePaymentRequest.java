package com.paymentgateway.payment;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * @param paymentMethodToken a provider-issued token for the customer's payment method (e.g. Stripe
 *     {@code pm_...}), produced client-side by the provider's own SDK. Never a card number: raw card
 *     data must not reach this service.
 */
public record CreatePaymentRequest(
        @Positive long amountMinor,
        @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
        @NotBlank @Size(max = 255) String paymentMethodToken) {

    Money toMoney() {
        try {
            return Money.of(amountMinor, currency);
        } catch (IllegalArgumentException e) {
            throw new InvalidPaymentRequestException("Unsupported currency: " + currency);
        }
    }

    /** Masks the token so logging a request can never leak it. */
    @Override
    public String toString() {
        return "CreatePaymentRequest[amountMinor=" + amountMinor + ", currency=" + currency
                + ", paymentMethodToken=***]";
    }
}
