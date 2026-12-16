package com.paymentgateway.provider.resilience;

import com.paymentgateway.provider.ProviderUnavailableException;

/**
 * The provider's circuit breaker is open: recent calls failed so often that this one was refused without
 * contacting the provider. To the caller it is just another "provider unavailable" (HTTP 503, retry with
 * the same Idempotency-Key), but it is never retried inside the gateway: hammering a provider that is
 * already failing is exactly what the breaker exists to stop.
 */
public class ProviderCircuitOpenException extends ProviderUnavailableException {

    public ProviderCircuitOpenException(String provider, String operation, Throwable cause) {
        super(provider, operation + " refused: circuit breaker is open", cause);
    }
}
