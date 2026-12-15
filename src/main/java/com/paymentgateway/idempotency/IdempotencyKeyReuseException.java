package com.paymentgateway.idempotency;

/** The same Idempotency-Key was sent with a different request (method, path or body). */
public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException() {
        // Deliberately no key or body in the message: neither belongs in logs or error text.
        super("Idempotency-Key was already used with a different request");
    }
}
