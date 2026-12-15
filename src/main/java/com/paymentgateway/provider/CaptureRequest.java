package com.paymentgateway.provider;

import java.util.Objects;
import java.util.UUID;

/** @param providerReference the reference returned by the earlier successful authorize */
public record CaptureRequest(UUID paymentId, String providerReference, String idempotencyKey) {

    public CaptureRequest {
        Objects.requireNonNull(paymentId, "paymentId");
        ProviderRequests.requireText(providerReference, "providerReference");
        ProviderRequests.requireText(idempotencyKey, "idempotencyKey");
    }
}
