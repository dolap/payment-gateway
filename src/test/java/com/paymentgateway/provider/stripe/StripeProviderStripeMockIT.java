package com.paymentgateway.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.RefundRequest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs StripeProvider against the real stripe-mock server, the same image docker-compose uses.
 *
 * <p>stripe-mock validates every request against Stripe's OpenAPI spec, so these tests prove our
 * requests are well-formed Stripe API calls. It is stateless and answers with canned fixtures, so
 * it cannot exercise decline/error behaviour: that is what the WireMock tests are for.
 */
@Testcontainers
class StripeProviderStripeMockIT {

    private static final int PORT = 12111;
    private static final UUID PAYMENT_ID = UUID.randomUUID();

    /** Pinned; keep in sync with docker-compose.yml. */
    private static final String STRIPE_MOCK_IMAGE = "stripe/stripe-mock:v0.207.0";

    @Container
    static final GenericContainer<?> STRIPE_MOCK = new GenericContainer<>(STRIPE_MOCK_IMAGE)
            .withExposedPorts(PORT)
            .waitingFor(Wait.forLogMessage(".*Listening for HTTP.*", 1));

    private StripeProvider providerWithKey(String apiKey) {
        String baseUrl = "http://" + STRIPE_MOCK.getHost() + ":" + STRIPE_MOCK.getMappedPort(PORT);
        return new StripeProvider(
                new StripeProperties(baseUrl, apiKey, Duration.ofSeconds(2), Duration.ofSeconds(10)),
                new ObjectMapper());
    }

    @Test
    void authorizeIsAValidStripeRequest() {
        StripeProvider provider = providerWithKey("sk_test_mock");

        // No ProviderRejectedException means stripe-mock's spec validation accepted every parameter.
        assertThatCode(() -> provider.authorize(
                        new AuthorizeRequest(PAYMENT_ID, Money.of(1000, "USD"), "pm_card_visa", "it-authorize")))
                .doesNotThrowAnyException();
    }

    @Test
    void captureAndCancelAreValidStripeRequestsEvenThoughTheyHaveNoParameters() {
        StripeProvider provider = providerWithKey("sk_test_mock");

        // Guards the "form Content-Type on an empty body" requirement: without it stripe-mock answers 400.
        assertThatCode(() -> provider.capture(new CaptureRequest(PAYMENT_ID, "pi_123", "it-capture")))
                .doesNotThrowAnyException();
        assertThatCode(() -> provider.cancel(new CancelRequest(PAYMENT_ID, "pi_123", "it-cancel")))
                .doesNotThrowAnyException();
    }

    @Test
    void refundSucceedsAndReturnsARefundReference() {
        StripeProvider provider = providerWithKey("sk_test_mock");

        ProviderResult result =
                provider.refund(new RefundRequest(PAYMENT_ID, "pi_123", Money.of(300, "USD"), "it-refund"));

        assertThat(result).isInstanceOfSatisfying(ProviderResult.Succeeded.class, s -> assertThat(s.providerReference())
                .startsWith("re_"));
    }

    @Test
    void aMalformedApiKeyIsRejectedAndNotRetryable() {
        StripeProvider provider = providerWithKey("not-a-stripe-key");

        assertThatThrownBy(() -> provider.refund(
                        new RefundRequest(PAYMENT_ID, "pi_123", Money.of(300, "USD"), "it-refund-bad-key")))
                .isInstanceOfSatisfying(ProviderRejectedException.class, e -> {
                    assertThat(e.httpStatus()).isEqualTo(401);
                    assertThat(e.retryable()).isFalse();
                });
    }
}
