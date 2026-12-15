package com.paymentgateway.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentgateway.payment.Money;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ProviderRouterTest {

    /** A named provider that does nothing: the router only cares about identity. */
    private record StubProvider(String name) implements PaymentProvider {
        @Override
        public ProviderResult authorize(AuthorizeRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProviderResult capture(CaptureRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProviderResult cancel(CancelRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProviderResult refund(RefundRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    private final PaymentProvider stripe = new StubProvider("stripe");
    private final PaymentProvider bank = new StubProvider("fake-bank");

    private static RoutingProperties.Rule rule(String provider, String... currencies) {
        return new RoutingProperties.Rule(Set.of(currencies), provider);
    }

    private ProviderRouter router(String defaultProvider, RoutingProperties.Rule... rules) {
        return new ProviderRouter(List.of(stripe, bank), new RoutingProperties(defaultProvider, List.of(rules)));
    }

    @Test
    void routesByCurrencyAccordingToTheRules() {
        ProviderRouter router = router("stripe", rule("fake-bank", "EUR", "GBP"));

        assertThat(router.select(Money.of(100, "EUR"))).isSameAs(bank);
        assertThat(router.select(Money.of(100, "GBP"))).isSameAs(bank);
    }

    @Test
    void fallsBackToTheDefaultProviderWhenNoRuleMatches() {
        ProviderRouter router = router("stripe", rule("fake-bank", "EUR"));

        assertThat(router.select(Money.of(100, "USD"))).isSameAs(stripe);
        assertThat(router.select(Money.of(100, "JPY"))).isSameAs(stripe);
    }

    @Test
    void theRulesDecideNotTheCode() {
        // Same providers, opposite configuration, opposite routing.
        assertThat(router("stripe", rule("fake-bank", "USD")).select(Money.of(1, "USD"))).isSameAs(bank);
        assertThat(router("fake-bank", rule("stripe", "USD")).select(Money.of(1, "USD"))).isSameAs(stripe);
    }

    @Test
    void withoutADefaultAnUnmatchedCurrencyCannotBeRouted() {
        ProviderRouter router = router(null, rule("fake-bank", "EUR"));

        assertThat(router.select(Money.of(1, "EUR"))).isSameAs(bank);
        assertThatThrownBy(() -> router.select(Money.of(1, "USD")))
                .isInstanceOf(NoProviderAvailableException.class)
                .hasMessageContaining("USD");
    }

    @Test
    void withNoRulesEverythingGoesToTheDefault() {
        ProviderRouter router = router("stripe");

        assertThat(router.select(Money.of(1, "EUR"))).isSameAs(stripe);
    }

    @Test
    void byNameResolvesTheProviderAPaymentWasCreatedWithIgnoringTheRules() {
        // The rules would now send EUR to fake-bank, but an existing payment stays with its provider.
        ProviderRouter router = router("stripe", rule("fake-bank", "EUR"));

        assertThat(router.byName("stripe")).isSameAs(stripe);
        assertThat(router.byName("fake-bank")).isSameAs(bank);
    }

    @Test
    void byNameRejectsAnUnknownProvider() {
        assertThatThrownBy(() -> router("stripe").byName("paypal"))
                .isInstanceOf(NoProviderAvailableException.class)
                .hasMessageContaining("paypal");
    }

    // ---- fail fast on bad configuration ----

    @Test
    void aRuleNamingAnUnknownProviderFailsAtStartup() {
        assertThatThrownBy(() -> router("stripe", rule("paypal", "EUR")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("paypal")
                .hasMessageContaining("fake-bank, stripe");
    }

    @Test
    void anUnknownDefaultProviderFailsAtStartup() {
        assertThatThrownBy(() -> router("paypal"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-provider")
                .hasMessageContaining("paypal");
    }

    @Test
    void anInvalidCurrencyCodeFailsAtStartup() {
        assertThatThrownBy(() -> router("stripe", rule("fake-bank", "EURO")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EURO");
    }

    @Test
    void aRuleWithNoCurrenciesFailsAtStartup() {
        assertThatThrownBy(() -> router("stripe", new RoutingProperties.Rule(Set.of(), "fake-bank")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aCurrencyClaimedByTwoRulesFailsAtStartup() {
        assertThatThrownBy(() -> router("stripe", rule("fake-bank", "EUR"), rule("stripe", "EUR", "GBP")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EUR")
                .hasMessageContaining("more than one rule");
    }

    @Test
    void twoProvidersWithTheSameNameFailAtStartup() {
        assertThatThrownBy(() -> new ProviderRouter(
                        List.of(stripe, new StubProvider("stripe")), new RoutingProperties("stripe", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stripe");
    }
}
