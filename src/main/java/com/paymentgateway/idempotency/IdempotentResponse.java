package com.paymentgateway.idempotency;

/**
 * What an idempotent operation answers with: an HTTP status and a body. {@code replayed} is true
 * when this is a stored answer to an earlier identical request rather than a fresh execution.
 */
public record IdempotentResponse<T>(int status, T body, boolean replayed) {

    public static <T> IdempotentResponse<T> of(int status, T body) {
        return new IdempotentResponse<>(status, body, false);
    }
}
