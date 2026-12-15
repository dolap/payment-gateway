package com.paymentgateway.idempotency;

/**
 * Another attempt with the same Idempotency-Key currently owns the key (its lease has not expired), or
 * this attempt lost ownership while it was running. Either way the client should retry later with the
 * same key: it will get the stored response once the other attempt completes.
 */
public class IdempotentRequestInProgressException extends RuntimeException {

    public IdempotentRequestInProgressException(String message) {
        super(message);
    }
}
