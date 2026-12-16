package com.paymentgateway.provider.resilience;

import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.timelimiter.TimeLimiter;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Wraps a provider so every call goes through, outermost first:
 *
 * <pre>
 * Retry  ->  CircuitBreaker  ->  TimeLimiter  ->  provider
 * </pre>
 *
 * Retry is outside the breaker so that <b>each attempt is seen by the breaker</b>: a retry storm cannot
 * hide from it, and once it opens the next attempt is refused immediately.
 *
 * <h2>What is retried</h2>
 * Only {@link ProviderUnavailableException}: the outcome is unknown, and the provider is asked again with
 * the same idempotency key, which it answers from its record rather than acting twice. That is safe only
 * for providers that {@linkplain PaymentProvider#deduplicatesByIdempotencyKey() deduplicate}; for any
 * other provider there is no retry layer at all, whatever the configuration says.
 *
 * <p>Never retried: a decline (a definite answer, returned not thrown), a
 * {@link ProviderRejectedException} (the request itself is wrong; repeating it cannot help), and an open
 * circuit (refusing is the point).
 *
 * <h2>What opens the breaker</h2>
 * Failures that say something about the provider's health: unavailability and timeouts. Declines are
 * normal business answers, and rejections are our own bug, so neither counts.
 */
final class ResilientPaymentProvider implements PaymentProvider {

    private final PaymentProvider delegate;
    private final CircuitBreaker breaker;
    private final Retry retry; // null: this provider must not be retried
    private final TimeLimiter timeLimiter;
    private final ExecutorService executor;

    ResilientPaymentProvider(
            PaymentProvider delegate, CircuitBreaker breaker, Retry retry, TimeLimiter timeLimiter, ExecutorService executor) {
        this.delegate = delegate;
        this.breaker = breaker;
        this.retry = retry;
        this.timeLimiter = timeLimiter;
        this.executor = executor;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public boolean deduplicatesByIdempotencyKey() {
        return delegate.deduplicatesByIdempotencyKey();
    }

    @Override
    public ProviderResult authorize(AuthorizeRequest request) {
        return run("authorize", () -> delegate.authorize(request));
    }

    @Override
    public ProviderResult capture(CaptureRequest request) {
        return run("capture", () -> delegate.capture(request));
    }

    @Override
    public ProviderResult cancel(CancelRequest request) {
        return run("cancel", () -> delegate.cancel(request));
    }

    @Override
    public ProviderResult refund(RefundRequest request) {
        return run("refund", () -> delegate.refund(request));
    }

    private ProviderResult run(String operation, Supplier<ProviderResult> call) {
        Callable<ProviderResult> attempt = () -> throughBreaker(operation, call);
        try {
            return retry == null ? attempt.call() : retry.executeCallable(attempt);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderUnavailableException(name(), operation + " failed unexpectedly", e);
        }
    }

    private ProviderResult throughBreaker(String operation, Supplier<ProviderResult> call) throws Exception {
        try {
            return breaker.executeCallable(() -> withTimeLimit(operation, call));
        } catch (CallNotPermittedException e) {
            throw new ProviderCircuitOpenException(name(), operation, e);
        }
    }

    /**
     * Runs the call on its own thread so it can be abandoned at the limit. The caller then knows only that
     * it got no answer, which is the same "outcome unknown" as any other timeout.
     */
    private ProviderResult withTimeLimit(String operation, Supplier<ProviderResult> call) throws Exception {
        try {
            return timeLimiter.executeFutureSupplier(() -> executor.submit((Callable<ProviderResult>) call::get));
        } catch (TimeoutException e) {
            throw new ProviderUnavailableException(
                    name(), operation + " timed out after " + timeLimiter.getTimeLimiterConfig().getTimeoutDuration(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderUnavailableException(name(), operation + " was interrupted", e);
        }
    }
}
