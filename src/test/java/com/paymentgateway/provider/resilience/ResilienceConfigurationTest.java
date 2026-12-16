package com.paymentgateway.provider.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.idempotency.IdempotencyProperties;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRouter;
import com.paymentgateway.provider.RoutingProperties;
import com.paymentgateway.provider.fakebank.FakeBankProperties;
import com.paymentgateway.provider.fakebank.FakeBankProvider;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResilienceConfigurationTest {

    private static ResilienceProperties.CircuitBreaker breaker() {
        return new ResilienceProperties.CircuitBreaker(20, 10, 50f, Duration.ofSeconds(30), 3);
    }

    @Test
    void worstCaseIsEveryAttemptAtItsLimitPlusTheLongestBackoffBeforeEachRetry() {
        var props = new ResilienceProperties(
                Duration.ofSeconds(10), new ResilienceProperties.Retry(3, Duration.ofMillis(100), 2.0), breaker());

        // 3 x 10s, plus backoffs of 100ms and 200ms at their +50% jitter ceiling (150ms + 300ms).
        assertThat(props.worstCaseCallDuration()).isEqualTo(Duration.ofMillis(30_450));
    }

    @Test
    void aSingleAttemptHasNoBackoff() {
        var props = new ResilienceProperties(
                Duration.ofSeconds(10), new ResilienceProperties.Retry(1, Duration.ofSeconds(5), 2.0), breaker());

        assertThat(props.worstCaseCallDuration()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void invalidSettingsFailFast() {
        assertThatThrownBy(() -> new ResilienceProperties.Retry(0, Duration.ofMillis(1), 2.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties.Retry(3, Duration.ZERO, 2.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties.Retry(3, Duration.ofMillis(1), 0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties.CircuitBreaker(0, 10, 50f, Duration.ofSeconds(1), 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties.CircuitBreaker(20, 10, 0f, Duration.ofSeconds(1), 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties.CircuitBreaker(20, 10, 101f, Duration.ofSeconds(1), 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResilienceProperties(Duration.ZERO, new ResilienceProperties.Retry(3, Duration.ofMillis(1), 2.0), breaker()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void startupFailsWhenTheLeaseCouldExpireMidCall() {
        var props = new ResilienceProperties(
                Duration.ofSeconds(15), new ResilienceProperties.Retry(3, Duration.ofMillis(200), 2.0), breaker());

        assertThatThrownBy(() -> new LeaseOutlastsProviderCalls(new IdempotencyProperties(Duration.ofSeconds(30)), props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lease-duration")
                .hasMessageContaining("3 attempts");
        assertThatThrownBy(() -> new LeaseOutlastsProviderCalls(new IdempotencyProperties(props.worstCaseCallDuration()), props))
                .as("equal is not enough: the lease must be strictly longer")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theShippedDefaultsSatisfyTheLeaseCheck() {
        var defaults = new ResilienceProperties(
                Duration.ofSeconds(15), new ResilienceProperties.Retry(3, Duration.ofMillis(200), 2.0), breaker());

        assertThatCode(() -> new LeaseOutlastsProviderCalls(new IdempotencyProperties(Duration.ofSeconds(60)), defaults))
                .doesNotThrowAnyException();
    }

    @Test
    void theRouterHandsOutProvidersWithTheirNamesIntactButProtected() {
        var resilience = new ProviderResilience(new ResilienceProperties(
                Duration.ofSeconds(5), new ResilienceProperties.Retry(3, Duration.ofMillis(1), 2.0), breaker()));
        try {
            PaymentProvider bank = new FakeBankProvider(new FakeBankProperties(Duration.ZERO, Duration.ZERO, 0));
            var router = new ProviderRouter(
                    List.of(bank),
                    new RoutingProperties("fake-bank", List.of()),
                    resilience);

            PaymentProvider served = router.byName("fake-bank");

            assertThat(served).isNotSameAs(bank);
            assertThat(served.name()).isEqualTo("fake-bank");
            assertThat(resilience.circuitBreakers().getAllCircuitBreakers()).extracting(cb -> cb.getName()).containsExactly("fake-bank");
        } finally {
            resilience.destroy();
        }
    }
}
