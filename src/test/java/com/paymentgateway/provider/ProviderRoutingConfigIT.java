package com.paymentgateway.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.fakebank.FakeBankProperties;
import com.paymentgateway.provider.stripe.StripeProperties;
import com.paymentgateway.testsupport.PostgresContainerSupport;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** The shipped application.yml: bindings, defaults and sample routing rules in the full app context. */
@SpringBootTest
class ProviderRoutingConfigIT extends PostgresContainerSupport {

    @Autowired
    ProviderRouter router;

    @Autowired
    StripeProperties stripe;

    @Autowired
    FakeBankProperties fakeBank;

    @Test
    void sampleRulesRouteEurAndGbpToTheFakeBankAndEverythingElseToStripe() {
        assertThat(router.select(Money.of(100, "EUR")).name()).isEqualTo("fake-bank");
        assertThat(router.select(Money.of(100, "GBP")).name()).isEqualTo("fake-bank");
        assertThat(router.select(Money.of(100, "USD")).name()).isEqualTo("stripe");
        assertThat(router.select(Money.of(100, "JPY")).name()).isEqualTo("stripe");
    }

    @Test
    void existingPaymentsResolveTheirProviderByName() {
        assertThat(router.byName("stripe").name()).isEqualTo("stripe");
        assertThat(router.byName("fake-bank").name()).isEqualTo("fake-bank");
    }

    @Test
    void stripeDefaultsPointAtStripeMock() {
        assertThat(stripe.baseUrl()).isEqualTo("http://localhost:12111");
        assertThat(stripe.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(stripe.readTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void fakeBankDefaultsSimulateALittleLatencyAndOccasionalFailure() {
        assertThat(fakeBank.minLatency()).isEqualTo(Duration.ofMillis(50));
        assertThat(fakeBank.maxLatency()).isEqualTo(Duration.ofMillis(300));
        assertThat(fakeBank.failureRate()).isEqualTo(0.1);
    }
}
