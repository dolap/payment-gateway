package com.paymentgateway.provider.resilience;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Time limit, retry and circuit-breaker settings applied around every provider call. Each provider gets
 * its own breaker, so one failing provider cannot block payments routed to another.
 *
 * @param callTimeout hard cap on <b>one attempt</b>, enforced by the time limiter on top of the HTTP
 *     client's own timeouts. Keep it above the adapter's connect + read timeouts, otherwise it cuts
 *     healthy calls short.
 */
@ConfigurationProperties("gateway.resilience")
public record ResilienceProperties(
        @DefaultValue("15s") Duration callTimeout,
        @DefaultValue Retry retry,
        @DefaultValue CircuitBreaker circuitBreaker) {

    /** Random spread applied to every backoff (+/-50%), so clients that failed together do not retry together. */
    static final double BACKOFF_JITTER = 0.5;

    public ResilienceProperties {
        requirePositive(callTimeout, "call-timeout");
    }

    /**
     * @param maxAttempts total attempts including the first; 1 disables retrying
     */
    public record Retry(
            @DefaultValue("3") int maxAttempts,
            @DefaultValue("200ms") Duration initialBackoff,
            @DefaultValue("2.0") double backoffMultiplier) {

        public Retry {
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("gateway.resilience.retry.max-attempts must be at least 1");
            }
            requirePositive(initialBackoff, "retry.initial-backoff");
            if (backoffMultiplier < 1.0) {
                throw new IllegalArgumentException("gateway.resilience.retry.backoff-multiplier must be at least 1");
            }
        }
    }

    /**
     * @param slidingWindowSize number of most recent calls the failure rate is computed over
     * @param minimumCalls calls needed in the window before the breaker may open
     * @param failureRateThreshold percentage of failed calls (1-100) that opens the breaker
     * @param waitDurationInOpenState how long calls are refused before probing the provider again
     * @param permittedCallsInHalfOpen probe calls let through while testing recovery
     */
    public record CircuitBreaker(
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumCalls,
            @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("30s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedCallsInHalfOpen) {

        public CircuitBreaker {
            if (slidingWindowSize < 1 || minimumCalls < 1 || permittedCallsInHalfOpen < 1) {
                throw new IllegalArgumentException("gateway.resilience.circuit-breaker sizes must be at least 1");
            }
            if (failureRateThreshold <= 0 || failureRateThreshold > 100) {
                throw new IllegalArgumentException(
                        "gateway.resilience.circuit-breaker.failure-rate-threshold must be in (0, 100]");
            }
            requirePositive(waitDurationInOpenState, "circuit-breaker.wait-duration-in-open-state");
        }
    }

    /**
     * The longest one request can spend inside a provider call: every attempt at its full time limit, plus
     * the longest backoff before each retry. The idempotency lease must outlast this, or a request that is
     * still legitimately running can be taken over.
     */
    public Duration worstCaseCallDuration() {
        Duration total = callTimeout.multipliedBy(retry.maxAttempts());
        double backoff = retry.initialBackoff().toMillis();
        for (int retry = 1; retry < this.retry.maxAttempts(); retry++) {
            total = total.plusMillis((long) Math.ceil(backoff * (1 + BACKOFF_JITTER)));
            backoff *= this.retry.backoffMultiplier();
        }
        return total;
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("gateway.resilience." + name + " must be positive");
        }
    }
}
