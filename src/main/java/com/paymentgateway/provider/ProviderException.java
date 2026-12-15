package com.paymentgateway.provider;

/**
 * A technical failure talking to a provider (as opposed to a business decline, which is a
 * {@link ProviderResult.Declined}). Messages deliberately carry the HTTP status and provider error
 * code only, never the provider's free-text message, which can echo request data such as tokens.
 */
public abstract class ProviderException extends RuntimeException {

    private final String provider;

    protected ProviderException(String provider, String message, Throwable cause) {
        super(provider + ": " + message, cause);
        this.provider = provider;
    }

    public String provider() {
        return provider;
    }

    /** Whether repeating the same request (same idempotency key) might succeed. */
    public abstract boolean retryable();
}
