package com.paymentgateway.reconciliation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param lookback how far back, by creation time, payments are compared
 * @param grace payments (on either side) changed more recently than this are skipped as still in flight
 */
@ConfigurationProperties("gateway.reconciliation")
public record ReconciliationProperties(
        @DefaultValue("24h") Duration lookback, @DefaultValue("5m") Duration grace) {

    public ReconciliationProperties {
        if (lookback.isNegative() || lookback.isZero()) {
            throw new IllegalArgumentException("gateway.reconciliation.lookback must be positive");
        }
        if (grace.isNegative()) {
            throw new IllegalArgumentException("gateway.reconciliation.grace must not be negative");
        }
    }
}
