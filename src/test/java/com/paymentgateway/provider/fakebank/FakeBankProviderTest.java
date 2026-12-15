package com.paymentgateway.provider.fakebank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FakeBankProviderTest {

    private static final UUID PAYMENT_ID = UUID.randomUUID();

    private final List<Duration> sleeps = new ArrayList<>();

    private FakeBankProvider bank(String min, String max, double failureRate, long seed) {
        var properties = new FakeBankProperties(parse(min), parse(max), failureRate);
        return new FakeBankProvider(properties, new Random(seed), sleeps::add);
    }

    private static Duration parse(String millis) {
        return Duration.ofMillis(Long.parseLong(millis));
    }

    enum Op {
        AUTHORIZE(p -> p.authorize(new AuthorizeRequest(PAYMENT_ID, Money.of(1000, "EUR"), "pm_x", "k"))),
        CAPTURE(p -> p.capture(new CaptureRequest(PAYMENT_ID, "fb_1", "k"))),
        CANCEL(p -> p.cancel(new CancelRequest(PAYMENT_ID, "fb_1", "k"))),
        REFUND(p -> p.refund(new RefundRequest(PAYMENT_ID, "fb_1", Money.of(100, "EUR"), "k")));

        final Function<FakeBankProvider, ProviderResult> call;

        Op(Function<FakeBankProvider, ProviderResult> call) {
            this.call = call;
        }
    }

    @ParameterizedTest
    @EnumSource(Op.class)
    void succeedsWhenTheFailureRateIsZero(Op op) {
        FakeBankProvider bank = bank("0", "0", 0.0, 1);

        for (int i = 0; i < 200; i++) {
            assertThat(op.call.apply(bank)).isInstanceOf(ProviderResult.Succeeded.class);
        }
    }

    @ParameterizedTest
    @EnumSource(Op.class)
    void alwaysFailsTransientlyWhenTheFailureRateIsOne(Op op) {
        FakeBankProvider bank = bank("0", "0", 1.0, 1);

        assertThatThrownBy(() -> op.call.apply(bank))
                .isInstanceOfSatisfying(ProviderUnavailableException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e.provider()).isEqualTo("fake-bank");
                });
    }

    @Test
    void failsAtRoughlyTheConfiguredRate() {
        FakeBankProvider bank = bank("0", "0", 0.3, 42); // seeded, so deterministic
        int calls = 10_000;
        int failures = 0;
        for (int i = 0; i < calls; i++) {
            try {
                Op.AUTHORIZE.call.apply(bank);
            } catch (ProviderUnavailableException e) {
                failures++;
            }
        }

        assertThat(failures / (double) calls).isBetween(0.27, 0.33);
    }

    @Test
    void sleepsAFixedLatencyWhenMinEqualsMax() {
        FakeBankProvider bank = bank("120", "120", 0.0, 1);

        Op.AUTHORIZE.call.apply(bank);
        Op.CAPTURE.call.apply(bank);

        assertThat(sleeps).containsExactly(Duration.ofMillis(120), Duration.ofMillis(120));
    }

    @Test
    void sleepsWithinTheConfiguredRangeAndActuallyVaries() {
        FakeBankProvider bank = bank("100", "300", 0.0, 7);

        for (int i = 0; i < 500; i++) {
            Op.AUTHORIZE.call.apply(bank);
        }

        assertThat(sleeps).hasSize(500).allSatisfy(d -> assertThat(d.toMillis()).isBetween(100L, 300L));
        assertThat(sleeps.stream().distinct().count()).isGreaterThan(50);
    }

    @Test
    void doesNotSleepWhenLatencyIsZero() {
        bank("0", "0", 0.0, 1).authorize(new AuthorizeRequest(PAYMENT_ID, Money.of(1, "EUR"), "pm_x", "k"));

        assertThat(sleeps).isEmpty();
    }

    @Test
    void failsAfterTheLatencyLikeARealSlowFailingProvider() {
        FakeBankProvider bank = bank("200", "200", 1.0, 1);

        assertThatThrownBy(() -> Op.AUTHORIZE.call.apply(bank)).isInstanceOf(ProviderUnavailableException.class);

        assertThat(sleeps).containsExactly(Duration.ofMillis(200));
    }

    @Test
    void anInterruptedSleepIsATransientFailureAndKeepsTheInterruptFlag() {
        var properties = new FakeBankProperties(Duration.ofMillis(10), Duration.ofMillis(10), 0.0);
        FakeBankProvider bank = new FakeBankProvider(properties, new Random(1), d -> {
            throw new InterruptedException();
        });

        try {
            assertThatThrownBy(() -> Op.AUTHORIZE.call.apply(bank)).isInstanceOf(ProviderUnavailableException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // clear the flag so it does not leak into other tests
        }
    }

    @Test
    void returnsProviderReferencesUsableForLaterOperations() {
        FakeBankProvider bank = bank("0", "0", 0.0, 1);

        var authorized = (ProviderResult.Succeeded) Op.AUTHORIZE.call.apply(bank);
        var captured = (ProviderResult.Succeeded) bank.capture(new CaptureRequest(PAYMENT_ID, authorized.providerReference(), "k"));

        assertThat(authorized.providerReference()).startsWith("fb_");
        assertThat(captured.providerReference()).isEqualTo(authorized.providerReference());
        assertThat(((ProviderResult.Succeeded) Op.REFUND.call.apply(bank)).providerReference()).startsWith("fbr_");
    }

    @Test
    void identifiesItselfAsFakeBank() {
        assertThat(bank("0", "0", 0.0, 1).name()).isEqualTo("fake-bank");
    }

    // ---- configuration validation ----

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new FakeBankProperties(Duration.ofMillis(-1), Duration.ZERO, 0.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FakeBankProperties(Duration.ofMillis(5), Duration.ofMillis(1), 0.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("min-latency");
        assertThatThrownBy(() -> new FakeBankProperties(Duration.ZERO, Duration.ZERO, 1.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FakeBankProperties(Duration.ZERO, Duration.ZERO, -0.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FakeBankProperties(Duration.ZERO, Duration.ZERO, Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
