package com.paymentgateway.provider.fakebank;

import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * A simulated bank with configurable latency and random transient failures, for demonstrating and
 * testing resilience (timeouts, retries, circuit breaking) without a real provider.
 *
 * <p>Failures are {@link ProviderUnavailableException}s, like a real provider's timeouts and 5xx. It
 * is stateless: it never declines and does not remember what it authorized.
 */
@Component
@EnableConfigurationProperties(FakeBankProperties.class)
public class FakeBankProvider implements PaymentProvider {

    public static final String NAME = "fake-bank";

    /** Indirection over {@code Thread.sleep} so tests can observe latency without waiting for it. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final FakeBankProperties properties;
    private final RandomGenerator random;
    private final Sleeper sleeper;
    private final FakeBankLedger ledger;

    @Autowired
    public FakeBankProvider(FakeBankProperties properties, FakeBankLedger ledger) {
        this(properties, new Random(), duration -> Thread.sleep(duration), ledger);
    }

    public FakeBankProvider(FakeBankProperties properties) {
        this(properties, new FakeBankLedger());
    }

    FakeBankProvider(FakeBankProperties properties, RandomGenerator random, Sleeper sleeper) {
        this(properties, random, sleeper, new FakeBankLedger());
    }

    FakeBankProvider(FakeBankProperties properties, RandomGenerator random, Sleeper sleeper, FakeBankLedger ledger) {
        this.properties = properties;
        this.random = random;
        this.sleeper = sleeper;
        this.ledger = ledger;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ProviderResult authorize(AuthorizeRequest request) {
        simulate("authorize");
        String reference = "fb_" + UUID.randomUUID();
        ledger.authorized(reference, request.amount().minorUnits(), request.amount().currency().getCurrencyCode());
        return new ProviderResult.Succeeded(reference);
    }

    @Override
    public ProviderResult capture(CaptureRequest request) {
        simulate("capture");
        ledger.captured(request.providerReference());
        return new ProviderResult.Succeeded(request.providerReference());
    }

    @Override
    public ProviderResult cancel(CancelRequest request) {
        simulate("cancel");
        ledger.canceled(request.providerReference());
        return new ProviderResult.Succeeded(request.providerReference());
    }

    @Override
    public ProviderResult refund(RefundRequest request) {
        simulate("refund");
        ledger.refunded(request.providerReference(), request.amount().minorUnits());
        return new ProviderResult.Succeeded("fbr_" + UUID.randomUUID());
    }

    private void simulate(String operation) {
        Duration latency = randomLatency();
        if (!latency.isZero()) {
            try {
                sleeper.sleep(latency);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProviderUnavailableException(NAME, operation + " was interrupted", e);
            }
        }
        if (random.nextDouble() < properties.failureRate()) {
            throw new ProviderUnavailableException(NAME, "simulated " + operation + " failure");
        }
    }

    private Duration randomLatency() {
        long min = properties.minLatency().toMillis();
        long max = properties.maxLatency().toMillis();
        return Duration.ofMillis(min == max ? min : min + random.nextLong(max - min + 1));
    }
}
