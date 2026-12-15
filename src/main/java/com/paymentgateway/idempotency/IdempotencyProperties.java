package com.paymentgateway.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param leaseDuration how long one attempt owns an IN_PROGRESS key. It must comfortably exceed the
 *     longest external call (connect + read timeout): if it is shorter, a slow but healthy attempt can
 *     be taken over while still running. That cannot cause a double charge (the provider deduplicates
 *     and the old attempt is fenced out) but it wastes work and produces spurious 409s.
 */
@ConfigurationProperties("gateway.idempotency")
public record IdempotencyProperties(@DefaultValue("60s") Duration leaseDuration) {

    public IdempotencyProperties {
        if (leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("gateway.idempotency.lease-duration must be positive");
        }
    }
}
