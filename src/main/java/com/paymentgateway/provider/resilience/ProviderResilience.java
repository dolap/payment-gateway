package com.paymentgateway.provider.resilience;

import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderUnavailableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** Builds the resilience wrapper for each provider, with one circuit breaker per provider. */
@Component
@EnableConfigurationProperties(ResilienceProperties.class)
public class ProviderResilience implements DisposableBean {

    private final ResilienceProperties properties;
    private final CircuitBreakerRegistry breakers;
    // Provider calls are blocking I/O that may be abandoned at the time limit: virtual threads make that cheap.
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ProviderResilience(ResilienceProperties properties) {
        this.properties = properties;
        ResilienceProperties.CircuitBreaker cb = properties.circuitBreaker();
        this.breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(cb.slidingWindowSize())
                .minimumNumberOfCalls(cb.minimumCalls())
                .failureRateThreshold(cb.failureRateThreshold())
                .waitDurationInOpenState(cb.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(cb.permittedCallsInHalfOpen())
                // Our own bug, not the provider's health: neither a success nor a failure.
                .ignoreExceptions(ProviderRejectedException.class)
                // Anything else that escapes a call (including a timeout) counts against the provider.
                .recordException(t -> !(t instanceof ProviderRejectedException))
                .build());
    }

    /** Returns {@code provider} wrapped in time limit, circuit breaker and (where safe) retry. */
    public PaymentProvider protect(PaymentProvider provider) {
        String name = provider.name();
        TimeLimiter timeLimiter = TimeLimiter.of(
                name,
                TimeLimiterConfig.custom()
                        .timeoutDuration(properties.callTimeout())
                        .cancelRunningFuture(true)
                        .build());
        Retry retry = provider.deduplicatesByIdempotencyKey() ? retryFor(name) : null;
        return new ResilientPaymentProvider(provider, breakers.circuitBreaker(name), retry, timeLimiter, executor);
    }

    /** The breakers, for health reporting and tests. */
    public CircuitBreakerRegistry circuitBreakers() {
        return breakers;
    }

    private Retry retryFor(String name) {
        ResilienceProperties.Retry r = properties.retry();
        return Retry.of(
                name,
                RetryConfig.custom()
                        .maxAttempts(r.maxAttempts())
                        .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(
                                r.initialBackoff().toMillis(), r.backoffMultiplier(), ResilienceProperties.BACKOFF_JITTER))
                        .retryExceptions(ProviderUnavailableException.class)
                        // Subclasses of a retried type are retried unless ignored: refusing is not retried.
                        .ignoreExceptions(ProviderCircuitOpenException.class, ProviderRejectedException.class)
                        .failAfterMaxAttempts(false) // surface the last real failure, not a wrapper
                        .build());
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
