package com.paymentgateway.provider;

/**
 * The provider refused the request itself: malformed, unauthenticated, forbidden, or referring to
 * something that does not exist. Retrying the same request will not help; this points at a bug or
 * misconfiguration on our side and should alert, not retry.
 */
public class ProviderRejectedException extends ProviderException {

    private final int httpStatus;
    private final String errorCode;

    public ProviderRejectedException(String provider, String message, int httpStatus, String errorCode) {
        super(provider, message, null);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** The provider's machine-readable error code, or null if it sent none. */
    public String errorCode() {
        return errorCode;
    }

    @Override
    public boolean retryable() {
        return false;
    }
}
