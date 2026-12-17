package com.paymentgateway.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.fakebank.FakeBankLedger;
import com.paymentgateway.provider.fakebank.FakeBankProvider;
import com.paymentgateway.provider.resilience.ProviderResilience;
import com.paymentgateway.provider.stripe.StripeProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Property binding and fail-fast validation, without starting the web app or a database. */
class ProviderConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(java.time.Clock.class, java.time.Clock::systemUTC)
            .withUserConfiguration(
                    StripeProvider.class, FakeBankProvider.class, FakeBankLedger.class, ProviderResilience.class,
                    ProviderRouter.class);

    private static final String[] VALID = {
        "gateway.providers.stripe.api-key=sk_test_x",
        "gateway.routing.default-provider=stripe",
        "gateway.routing.rules[0].currencies=EUR,GBP",
        "gateway.routing.rules[0].provider=fake-bank"
    };

    @Test
    void validConfigurationBindsAndRoutes() {
        runner.withPropertyValues(VALID).run(context -> {
            assertThat(context).hasNotFailed();
            ProviderRouter router = context.getBean(ProviderRouter.class);
            assertThat(router.select(Money.of(1, "EUR")).name()).isEqualTo("fake-bank");
            assertThat(router.select(Money.of(1, "USD")).name()).isEqualTo("stripe");
        });
    }

    @Test
    void theStripeApiKeyIsRequiredAndNeverDefaulted() {
        runner.withPropertyValues("gateway.routing.default-provider=stripe").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("api-key must be set");
        });
    }

    @Test
    void invalidResilienceSettingsStopStartup() {
        runner.withPropertyValues(VALID)
                .withPropertyValues("gateway.resilience.retry.max-attempts=0")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("max-attempts");
                });
    }

    @Test
    void anOutOfRangeFailureRateStopsStartup() {
        runner.withPropertyValues(VALID)
                .withPropertyValues("gateway.providers.fake-bank.failure-rate=1.5")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("failure-rate");
                });
    }

    @Test
    void aRoutingRuleForAnUnknownProviderStopsStartup() {
        runner.withPropertyValues(
                        "gateway.providers.stripe.api-key=sk_test_x",
                        "gateway.routing.rules[0].currencies=EUR",
                        "gateway.routing.rules[0].provider=paypal")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("unknown provider 'paypal'");
                });
    }
}
