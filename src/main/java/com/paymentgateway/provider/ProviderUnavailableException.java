package com.paymentgateway.provider;

/**
 * Transient failure: timeout, connection error, 5xx, rate limiting, or an unreadable response. The
 * operation may or may not have been applied at the provider, so callers must retry with the same
 * idempotency key rather than issuing a fresh request.
 */
public class ProviderUnavailableException extends ProviderException {

    public ProviderUnavailableException(String provider, String message) {
        this(provider, message, null);
    }

    public ProviderUnavailableException(String provider, String message, Throwable cause) {
        super(provider, message, cause);
    }

    @Override
    public boolean retryable() {
        return true;
    }
}
