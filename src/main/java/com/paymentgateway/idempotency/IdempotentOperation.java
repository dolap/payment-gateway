package com.paymentgateway.idempotency;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * An operation that {@link IdempotencyService} runs at most once per Idempotency-Key, in three phases
 * so that no database transaction is open while an external system is being called.
 *
 * @param <T> the type of the HTTP response body
 * @param <R> what the external call returns
 */
public interface IdempotentOperation<T, R> {

    /**
     * Phase 1, inside the transaction that claims the key. Creates the durable local state the rest of
     * the operation needs (e.g. a payment in CREATED) and returns its id, or null if there is none.
     *
     * <p>Runs <b>once per key</b>. If a later attempt takes the key over, this is not repeated: the
     * stored id is handed to {@link #callExternal} and {@link #complete} instead, so the resource is
     * resumed rather than duplicated.
     */
    UUID prepare();

    /**
     * Phase 2, <b>outside any transaction</b>. May run more than once for one key (after a crash, a
     * timeout or an expired lease), so it must be safe to repeat: forward {@code externalIdempotencyKey}
     * to the provider so it deduplicates.
     *
     * <p>Return a definite outcome (including a business decline). Throw only when the outcome is
     * unknown or the attempt failed: the service then releases the lease so a retry can proceed at once.
     *
     * @param externalIdempotencyKey stable across attempts; the client's own Idempotency-Key
     */
    R callExternal(UUID resourceId, String externalIdempotencyKey);

    /**
     * Phase 3, inside the transaction that marks the key COMPLETED. Applies the outcome to local state
     * and returns the response to store and replay. Its effects and the completion commit together or
     * not at all, and only if this attempt still owns the key.
     */
    IdempotentResponse<T> complete(UUID resourceId, R externalResult);

    /** An operation with no external call: all of its work happens in phase 3's single transaction. */
    static <T> IdempotentOperation<T, Void> local(Supplier<IdempotentResponse<T>> action) {
        return new IdempotentOperation<>() {
            @Override
            public UUID prepare() {
                return null;
            }

            @Override
            public Void callExternal(UUID resourceId, String externalIdempotencyKey) {
                return null;
            }

            @Override
            public IdempotentResponse<T> complete(UUID resourceId, Void externalResult) {
                return action.get();
            }
        };
    }
}
