package com.paymentgateway.provider;

import com.paymentgateway.payment.Money;
import java.util.Objects;
import java.util.UUID;

/**
 * @param paymentMethodToken a provider-issued token for the customer's payment method (e.g. Stripe
 *     {@code pm_...}). Never a raw card number: card data must not enter this system.
 * @param idempotencyKey sent to the provider so a retried call is applied at most once
 */
public record AuthorizeRequest(UUID paymentId, Money amount, String paymentMethodToken, String idempotencyKey) {

    public AuthorizeRequest {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(amount, "amount");
        ProviderRequests.requireText(paymentMethodToken, "paymentMethodToken");
        ProviderRequests.requireText(idempotencyKey, "idempotencyKey");
        if (amount.isZero()) {
            throw new IllegalArgumentException("amount must be positive");
        }
    }

    /** Masks the token so it can never end up in a log line by accident. */
    @Override
    public String toString() {
        return "AuthorizeRequest[paymentId=" + paymentId + ", amount=" + amount
                + ", paymentMethodToken=***, idempotencyKey=" + idempotencyKey + "]";
    }
}
