package com.paymentgateway.provider.resilience;

import com.paymentgateway.idempotency.IdempotencyProperties;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Fails startup if the idempotency lease can expire while a request is still legitimately inside a
 * provider call. With retries a request can legitimately run for attempts x time limit plus backoff, and
 * a lease shorter than that lets a retry from the client take the key over mid-flight.
 */
@Component
@EnableConfigurationProperties({IdempotencyProperties.class, ResilienceProperties.class})
class LeaseOutlastsProviderCalls {

    LeaseOutlastsProviderCalls(IdempotencyProperties idempotency, ResilienceProperties resilience) {
        Duration worstCase = resilience.worstCaseCallDuration();
        if (idempotency.leaseDuration().compareTo(worstCase) <= 0) {
            throw new IllegalStateException("gateway.idempotency.lease-duration (" + idempotency.leaseDuration()
                    + ") must be longer than the worst-case provider call time of " + worstCase + " ("
                    + resilience.retry().maxAttempts() + " attempts x call-timeout " + resilience.callTimeout()
                    + " plus backoff). Raise the lease or lower call-timeout / retry.max-attempts.");
        }
    }
}
