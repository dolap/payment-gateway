package com.paymentgateway.provider.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import com.paymentgateway.provider.fakebank.FakeBankProperties;
import com.paymentgateway.provider.fakebank.FakeBankProvider;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Retry, time limit and circuit breaker around providers. No Spring, no containers: fast and exact. */
class ProviderResilienceTest {

    private static final UUID PAYMENT = UUID.randomUUID();
    private static final Money AMOUNT = Money.of(1000, "USD");

    private ProviderResilience resilience;

    @AfterEach
    void tearDown() {
        if (resilience != null) {
            resilience.destroy();
        }
    }

    private static ResilienceProperties properties(
            Duration callTimeout, int maxAttempts, int window, int minCalls, Duration openFor, int halfOpenCalls) {
        return new ResilienceProperties(
                callTimeout,
                new ResilienceProperties.Retry(maxAttempts, Duration.ofMillis(1), 1.0),
                new ResilienceProperties.CircuitBreaker(window, minCalls, 50f, openFor, halfOpenCalls));
    }

    /** Generous limits, three attempts, and a breaker that opens after 5 calls at >=50% failures. */
    private PaymentProvider protect(PaymentProvider provider) {
        return protect(provider, properties(Duration.ofSeconds(5), 3, 10, 5, Duration.ofSeconds(30), 2));
    }

    private PaymentProvider protect(PaymentProvider provider, ResilienceProperties properties) {
        resilience = new ProviderResilience(properties);
        return resilience.protect(provider);
    }

    private CircuitBreaker breakerOf(String provider) {
        return resilience.circuitBreakers().circuitBreaker(provider);
    }

    // ---------- test doubles ----------

    /** A provider that does what the test scripts, one behaviour per call, and records what it was sent. */
    static final class Scripted implements PaymentProvider {
        private final String name;
        private final boolean deduplicates;
        private final IntFunction<ProviderResult> behaviour; // argument: 1-based call number
        final AtomicInteger calls = new AtomicInteger();
        final List<String> keys = Collections.synchronizedList(new ArrayList<>());
        final AtomicBoolean interrupted = new AtomicBoolean();

        Scripted(String name, boolean deduplicates, IntFunction<ProviderResult> behaviour) {
            this.name = name;
            this.deduplicates = deduplicates;
            this.behaviour = behaviour;
        }

        static Scripted deduplicating(IntFunction<ProviderResult> behaviour) {
            return new Scripted("stripe", true, behaviour);
        }

        static Scripted notDeduplicating(IntFunction<ProviderResult> behaviour) {
            return new Scripted("fake-bank", false, behaviour);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean deduplicatesByIdempotencyKey() {
            return deduplicates;
        }

        private ProviderResult act(String key) {
            keys.add(key);
            try {
                return behaviour.apply(calls.incrementAndGet());
            } catch (SleepInterrupted e) {
                interrupted.set(true);
                throw new ProviderUnavailableException(name, "interrupted");
            }
        }

        @Override
        public ProviderResult authorize(AuthorizeRequest r) {
            return act(r.idempotencyKey());
        }

        @Override
        public ProviderResult capture(CaptureRequest r) {
            return act(r.idempotencyKey());
        }

        @Override
        public ProviderResult cancel(CancelRequest r) {
            return act(r.idempotencyKey());
        }

        @Override
        public ProviderResult refund(RefundRequest r) {
            return act(r.idempotencyKey());
        }
    }

    private static final class SleepInterrupted extends RuntimeException {}

    private static ProviderResult sleepThenSucceed(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new SleepInterrupted();
        }
        return OK;
    }

    private static final ProviderResult OK = new ProviderResult.Succeeded("ref_1");

    private static ProviderUnavailableException unavailable() {
        return new ProviderUnavailableException("stripe", "HTTP 503");
    }

    private static ProviderRejectedException rejected() {
        return new ProviderRejectedException("stripe", "HTTP 400", 400, "invalid_request");
    }

    private static AuthorizeRequest authorize(String key) {
        return new AuthorizeRequest(PAYMENT, AMOUNT, "pm_card_visa", key);
    }

    private static Stream<Arguments> everyOperation() {
        return Stream.of(
                Arguments.of("authorize", (Function<PaymentProvider, ProviderResult>) p -> p.authorize(authorize("k"))),
                Arguments.of("capture", (Function<PaymentProvider, ProviderResult>) p -> p.capture(new CaptureRequest(PAYMENT, "pi_1", "k"))),
                Arguments.of("cancel", (Function<PaymentProvider, ProviderResult>) p -> p.cancel(new CancelRequest(PAYMENT, "pi_1", "k"))),
                Arguments.of("refund", (Function<PaymentProvider, ProviderResult>) p -> p.refund(new RefundRequest(PAYMENT, "pi_1", AMOUNT, "k"))));
    }

    // =====================================================================================
    // Retry
    // =====================================================================================

    @Nested
    class Retrying {

        @Test
        void aTransientFailureIsRetriedWithTheSameIdempotencyKeyUntilItSucceeds() {
            Scripted stripe = Scripted.deduplicating(n -> {
                if (n < 3) {
                    throw unavailable();
                }
                return OK;
            });

            ProviderResult result = protect(stripe).authorize(authorize("client-key-1"));

            assertThat(result).isEqualTo(OK);
            assertThat(stripe.calls).hasValue(3);
            assertThat(stripe.keys).as("every attempt carried the same key, so the provider can deduplicate")
                    .containsExactly("client-key-1", "client-key-1", "client-key-1");
        }

        @Test
        void afterTheLastAttemptTheRealFailureIsSurfacedNotAWrapper() {
            Scripted stripe = Scripted.deduplicating(n -> {
                throw unavailable();
            });

            assertThatThrownBy(() -> protect(stripe).authorize(authorize("k")))
                    .isExactlyInstanceOf(ProviderUnavailableException.class)
                    .hasMessageContaining("HTTP 503");
            assertThat(stripe.calls).as("exactly max-attempts, no more").hasValue(3);
        }

        @ParameterizedTest(name = "{0} is retried")
        @MethodSource("com.paymentgateway.provider.resilience.ProviderResilienceTest#everyOperation")
        void everyOperationOfADeduplicatingProviderIsRetried(String name, Function<PaymentProvider, ProviderResult> op) {
            Scripted stripe = Scripted.deduplicating(n -> {
                if (n == 1) {
                    throw unavailable();
                }
                return OK;
            });

            assertThat(op.apply(protect(stripe))).isEqualTo(OK);
            assertThat(stripe.calls).hasValue(2);
        }

        @Test
        void aRejectionIsNeverRetriedBecauseTheRequestItselfIsWrong() {
            Scripted stripe = Scripted.deduplicating(n -> {
                throw rejected();
            });

            assertThatThrownBy(() -> protect(stripe).authorize(authorize("k")))
                    .isInstanceOf(ProviderRejectedException.class);
            assertThat(stripe.calls).hasValue(1);
        }

        @Test
        void aDeclineIsADefiniteAnswerAndIsNeverRetried() {
            ProviderResult declined = new ProviderResult.Declined("insufficient_funds", "no");
            Scripted stripe = Scripted.deduplicating(n -> declined);

            assertThat(protect(stripe).authorize(authorize("k"))).isEqualTo(declined);
            assertThat(stripe.calls).hasValue(1);
        }

        @ParameterizedTest(name = "{0} is NOT retried on a provider that does not deduplicate")
        @MethodSource("com.paymentgateway.provider.resilience.ProviderResilienceTest#everyOperation")
        void aProviderThatDoesNotDeduplicateIsNeverRetriedWhateverTheConfiguration(
                String name, Function<PaymentProvider, ProviderResult> op) {
            Scripted bank = Scripted.notDeduplicating(n -> {
                throw unavailable();
            });
            PaymentProvider protectedBank = protect(bank); // max-attempts is 3

            assertThatThrownBy(() -> op.apply(protectedBank)).isInstanceOf(ProviderUnavailableException.class);
            assertThat(bank.calls).as("a second call could act twice").hasValue(1);
        }

        @Test
        void maxAttemptsOfOneTurnsRetryOff() {
            Scripted stripe = Scripted.deduplicating(n -> {
                throw unavailable();
            });

            assertThatThrownBy(() -> protect(stripe, properties(Duration.ofSeconds(5), 1, 10, 5, Duration.ofSeconds(30), 2))
                            .authorize(authorize("k")))
                    .isInstanceOf(ProviderUnavailableException.class);
            assertThat(stripe.calls).hasValue(1);
        }
    }

    // =====================================================================================
    // Time limit
    // =====================================================================================

    @Nested
    class TimeLimit {

        private final ResilienceProperties quick = properties(Duration.ofMillis(150), 3, 10, 5, Duration.ofSeconds(30), 2);

        @Test
        void aCallSlowerThanTheLimitIsAbandonedAsUnavailableAndInterrupted() throws Exception {
            Scripted bank = Scripted.notDeduplicating(n -> sleepThenSucceed(5_000));
            long start = System.nanoTime();

            assertThatThrownBy(() -> protect(bank, quick).authorize(authorize("k")))
                    .isInstanceOf(ProviderUnavailableException.class)
                    .hasMessageContaining("timed out");

            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("did not wait for the slow call").isLessThan(Duration.ofSeconds(2));
            long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (!bank.interrupted.get() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(bank.interrupted).as("the abandoned call was cancelled, not left running").isTrue();
        }

        @Test
        void aTimeoutIsTransientSoADeduplicatingProviderIsRetriedAndTheSecondCallCanSucceed() {
            Scripted stripe = Scripted.deduplicating(n -> n == 1 ? sleepThenSucceed(5_000) : OK);

            assertThat(protect(stripe, quick).authorize(authorize("k"))).isEqualTo(OK);
            assertThat(stripe.calls).hasValue(2);
            assertThat(stripe.keys).containsExactly("k", "k");
        }

        @Test
        void aCallWithinTheLimitIsUntouched() {
            Scripted stripe = Scripted.deduplicating(n -> sleepThenSucceed(20));

            assertThat(protect(stripe, quick).authorize(authorize("k"))).isEqualTo(OK);
            assertThat(stripe.calls).hasValue(1);
        }
    }

    // =====================================================================================
    // Circuit breaker
    // =====================================================================================

    @Nested
    class Breaker {

        /** A real FakeBankProvider that fails every call, with a counter on what actually reaches it. */
        private Scripted alwaysFailingFakeBank() {
            FakeBankProvider real = new FakeBankProvider(new FakeBankProperties(Duration.ZERO, Duration.ZERO, 1.0));
            return new Scripted("fake-bank", false, n -> real.authorize(authorize("k")));
        }

        @Test
        void theCircuitOpensWhenFakeBankFailsRepeatedlyAndThenStopsCallingIt() {
            Scripted bank = alwaysFailingFakeBank();
            PaymentProvider protectedBank = protect(bank); // opens at >=50% failures once 5 calls were seen

            for (int i = 1; i <= 5; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k")))
                        .as("call %d reaches the bank and fails", i)
                        .isExactlyInstanceOf(ProviderUnavailableException.class)
                        .hasMessageContaining("simulated authorize failure");
            }
            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(bank.calls).hasValue(5);

            for (int i = 0; i < 20; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k")))
                        .isExactlyInstanceOf(ProviderCircuitOpenException.class)
                        .isInstanceOf(ProviderUnavailableException.class) // still a 503 to the client
                        .hasMessageContaining("circuit breaker is open");
            }
            assertThat(bank.calls).as("an open circuit protects the bank: 20 more calls, none reached it").hasValue(5);
        }

        @Test
        void theCircuitDoesNotOpenBeforeTheMinimumNumberOfCalls() {
            Scripted bank = alwaysFailingFakeBank();
            PaymentProvider protectedBank = protect(bank);

            for (int i = 0; i < 4; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);
            }

            assertThat(breakerOf("fake-bank").getState()).as("4 failures is too small a sample to judge").isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        void aFailureRateBelowTheThresholdLeavesTheCircuitClosed() {
            // 2 failures in 10 calls: 20% < 50%.
            Scripted bank = Scripted.notDeduplicating(n -> {
                if (n == 3 || n == 7) {
                    throw unavailable();
                }
                return OK;
            });
            PaymentProvider protectedBank = protect(bank, properties(Duration.ofSeconds(5), 1, 10, 5, Duration.ofSeconds(30), 2));

            for (int i = 1; i <= 10; i++) {
                try {
                    protectedBank.authorize(authorize("k"));
                } catch (ProviderUnavailableException expected) {
                    // the two scripted failures
                }
            }

            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(bank.calls).hasValue(10);
        }

        @Test
        void timeoutsCountAsFailuresAndOpenTheCircuit() {
            Scripted bank = Scripted.notDeduplicating(n -> sleepThenSucceed(5_000));
            PaymentProvider protectedBank = protect(bank, properties(Duration.ofMillis(50), 1, 10, 5, Duration.ofSeconds(30), 2));

            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).hasMessageContaining("timed out");
            }

            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        @Test
        void declinesAndRejectionsSayNothingAboutProviderHealthAndNeverOpenTheCircuit() {
            Scripted stripe = Scripted.deduplicating(n -> {
                if (n % 2 == 0) {
                    throw rejected();
                }
                return new ProviderResult.Declined("card_declined", "no");
            });
            PaymentProvider protectedStripe = protect(stripe);

            for (int i = 0; i < 40; i++) {
                try {
                    protectedStripe.authorize(authorize("k"));
                } catch (ProviderRejectedException expected) {
                    // every second call
                }
            }

            assertThat(breakerOf("stripe").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(stripe.calls).hasValue(40);
        }

        @Test
        void anOpenCircuitIsNotRetriedEvenForAProviderThatIsSafeToRetry() {
            Scripted stripe = Scripted.deduplicating(n -> {
                throw unavailable();
            });
            // 3 attempts per request; window 6 and minimum 6 -> opens during the second request.
            PaymentProvider protectedStripe = protect(stripe, properties(Duration.ofSeconds(5), 3, 6, 6, Duration.ofSeconds(30), 2));

            assertThatThrownBy(() -> protectedStripe.authorize(authorize("k"))).isExactlyInstanceOf(ProviderUnavailableException.class);
            assertThat(stripe.calls).hasValue(3);
            assertThatThrownBy(() -> protectedStripe.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);

            assertThat(breakerOf("stripe").getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(stripe.calls).as("3 + 3 attempts opened it").hasValue(6);

            assertThatThrownBy(() -> protectedStripe.authorize(authorize("k"))).isExactlyInstanceOf(ProviderCircuitOpenException.class);
            assertThat(stripe.calls).as("refused at once: not called").hasValue(6);
            // Refusals never reach the provider, so only the breaker can show whether the refusal was retried:
            // one refused attempt, not max-attempts of them.
            assertThat(breakerOf("stripe").getMetrics().getNumberOfNotPermittedCalls())
                    .as("refused once, not retried").isEqualTo(1);
        }

        @Test
        void everyAttemptOfARetriedRequestIsCountedByTheBreaker() {
            Scripted stripe = Scripted.deduplicating(n -> {
                throw unavailable();
            });
            PaymentProvider protectedStripe = protect(stripe); // 3 attempts, opens after 5 failures

            assertThatThrownBy(() -> protectedStripe.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);
            assertThat(breakerOf("stripe").getMetrics().getNumberOfFailedCalls()).as("a retry storm cannot hide from the breaker").isEqualTo(3);
        }

        @Test
        void afterTheWaitTheCircuitProbesAndClosesOnceTheProviderHasRecovered() throws Exception {
            AtomicBoolean healthy = new AtomicBoolean();
            Scripted bank = Scripted.notDeduplicating(n -> {
                if (!healthy.get()) {
                    throw unavailable();
                }
                return OK;
            });
            PaymentProvider protectedBank = protect(bank, properties(Duration.ofSeconds(5), 1, 10, 5, Duration.ofMillis(150), 2));
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);
            }
            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);

            healthy.set(true);
            Thread.sleep(250); // past the open duration

            assertThat(protectedBank.authorize(authorize("k"))).isEqualTo(OK);
            assertThat(breakerOf("fake-bank").getState()).as("probing").isEqualTo(CircuitBreaker.State.HALF_OPEN);
            assertThat(protectedBank.authorize(authorize("k"))).isEqualTo(OK);
            assertThat(breakerOf("fake-bank").getState()).as("two good probes: recovered").isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        void aFailedProbeOpensTheCircuitAgain() throws Exception {
            Scripted bank = Scripted.notDeduplicating(n -> {
                throw unavailable();
            });
            PaymentProvider protectedBank = protect(bank, properties(Duration.ofSeconds(5), 1, 10, 5, Duration.ofMillis(150), 2));
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);
            }
            Thread.sleep(250);

            assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isExactlyInstanceOf(ProviderUnavailableException.class);
            assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isExactlyInstanceOf(ProviderUnavailableException.class);

            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        @Test
        void eachProviderHasItsOwnBreakerSoOneOutageDoesNotBlockTheOther() {
            Scripted bank = alwaysFailingFakeBank();
            Scripted stripe = Scripted.deduplicating(n -> OK);
            resilience = new ProviderResilience(properties(Duration.ofSeconds(5), 3, 10, 5, Duration.ofSeconds(30), 2));
            PaymentProvider protectedBank = resilience.protect(bank);
            PaymentProvider protectedStripe = resilience.protect(stripe);

            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> protectedBank.authorize(authorize("k"))).isInstanceOf(ProviderUnavailableException.class);
            }

            assertThat(breakerOf("fake-bank").getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(protectedStripe.authorize(authorize("k"))).isEqualTo(OK);
            assertThat(breakerOf("stripe").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    // =====================================================================================
    // Wrapper behaviour
    // =====================================================================================

    @Test
    void theWrapperKeepsTheProvidersNameAndDeduplicationCapability() {
        PaymentProvider stripe = protect(Scripted.deduplicating(n -> OK));
        assertThat(stripe.name()).isEqualTo("stripe");
        assertThat(stripe.deduplicatesByIdempotencyKey()).isTrue();

        PaymentProvider bank = protect(Scripted.notDeduplicating(n -> OK));
        assertThat(bank.name()).isEqualTo("fake-bank");
        assertThat(bank.deduplicatesByIdempotencyKey()).isFalse();
    }
}
