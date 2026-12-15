package com.paymentgateway.provider.fakebank;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Knobs of the simulated bank. Each call sleeps a random duration in [minLatency, maxLatency], then
 * fails with probability {@code failureRate}.
 *
 * @param failureRate probability in [0, 1] that a call fails with a transient (retryable) error
 */
@ConfigurationProperties("gateway.providers.fake-bank")
public record FakeBankProperties(
        @DefaultValue("0ms") Duration minLatency,
        @DefaultValue("0ms") Duration maxLatency,
        @DefaultValue("0") double failureRate) {

    public FakeBankProperties {
        if (minLatency.isNegative() || maxLatency.isNegative()) {
            throw new IllegalArgumentException("fake-bank latencies must not be negative");
        }
        if (minLatency.compareTo(maxLatency) > 0) {
            throw new IllegalArgumentException("fake-bank min-latency must not exceed max-latency");
        }
        if (Double.isNaN(failureRate) || failureRate < 0.0 || failureRate > 1.0) {
            throw new IllegalArgumentException("fake-bank failure-rate must be between 0 and 1");
        }
    }
}
