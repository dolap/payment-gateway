package com.paymentgateway.provider;

import com.paymentgateway.payment.Money;
import java.util.Objects;
import java.util.UUID;

/**
 * @param providerReference the reference returned by the earlier successful authorize
 * @param idempotencyKey must be unique per refund: two different partial refunds of one payment
 *     need two different keys, or the provider would treat the second as a replay of the first
 */
public record RefundRequest(UUID paymentId, String providerReference, Money amount, String idempotencyKey) {

    public RefundRequest {
        Objects.requireNonNull(paymentId, "paymentId");
        ProviderRequests.requireText(providerReference, "providerReference");
        Objects.requireNonNull(amount, "amount");
        ProviderRequests.requireText(idempotencyKey, "idempotencyKey");
        if (amount.isZero()) {
            throw new IllegalArgumentException("amount must be positive");
        }
    }
}
