package com.paymentgateway.provider.stripe;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.paymentgateway.payment.Money;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Drives StripeProvider against WireMock, which (unlike stripe-mock) can answer with errors, delays
 * and broken connections on demand. Every failure mode is checked for all four operations.
 */
class StripeProviderWireMockTest {

    private static final String API_KEY = "sk_test_wiremock_key";
    private static final String PAYMENT_METHOD_TOKEN = "pm_secret_token_123";
    private static final UUID PAYMENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Money AMOUNT = Money.of(1000, "USD");
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);
    private static final int SLOWER_THAN_TIMEOUT_MS = 3000;

    @RegisterExtension
    static WireMockExtension wm =
            WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    StripeProvider provider;

    @BeforeEach
    void setUp() {
        provider = providerFor(wm.baseUrl());
    }

    private static StripeProvider providerFor(String baseUrl) {
        // Read timeout is short enough to keep the timeout tests quick, yet generous enough that a cold
        // JVM's first requests (class loading, JIT) are not mistaken for a slow provider.
        return new StripeProvider(
                new StripeProperties(baseUrl, API_KEY, Duration.ofSeconds(2), READ_TIMEOUT), new ObjectMapper());
    }

    /** One entry per provider operation: where it goes, how to call it, what a success looks like. */
    enum Op {
        AUTHORIZE(
                "/v1/payment_intents",
                p -> p.authorize(new AuthorizeRequest(PAYMENT_ID, AMOUNT, PAYMENT_METHOD_TOKEN, "idem-authorize")),
                "{\"id\":\"pi_1\",\"object\":\"payment_intent\",\"status\":\"requires_capture\"}",
                "pi_1"),
        CAPTURE(
                "/v1/payment_intents/pi_1/capture",
                p -> p.capture(new CaptureRequest(PAYMENT_ID, "pi_1", "idem-capture")),
                "{\"id\":\"pi_1\",\"object\":\"payment_intent\",\"status\":\"succeeded\"}",
                "pi_1"),
        CANCEL(
                "/v1/payment_intents/pi_1/cancel",
                p -> p.cancel(new CancelRequest(PAYMENT_ID, "pi_1", "idem-cancel")),
                "{\"id\":\"pi_1\",\"object\":\"payment_intent\",\"status\":\"canceled\"}",
                "pi_1"),
        REFUND(
                "/v1/refunds",
                p -> p.refund(new RefundRequest(PAYMENT_ID, "pi_1", Money.of(300, "USD"), "idem-refund")),
                "{\"id\":\"re_1\",\"object\":\"refund\",\"status\":\"succeeded\"}",
                "re_1");

        final String path;
        final Function<StripeProvider, ProviderResult> call;
        final String successBody;
        final String reference;

        Op(String path, Function<StripeProvider, ProviderResult> call, String successBody, String reference) {
            this.path = path;
            this.call = call;
            this.successBody = successBody;
            this.reference = reference;
        }

        ProviderResult callOn(StripeProvider provider) {
            return call.apply(provider);
        }
    }

    private void stub(Op op, int status, String body) {
        wm.stubFor(post(urlPathEqualTo(op.path))
                .willReturn(aResponse()
                        .withStatus(status)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    /** Cross product of every operation with each given value. */
    private static Stream<Arguments> everyOpWith(Object... values) {
        return Stream.of(Op.values()).flatMap(op -> Stream.of(values).map(v -> Arguments.of(op, v)));
    }

    // ---------------- success and request shape ----------------

    @ParameterizedTest
    @EnumSource(Op.class)
    void successIsMappedToTheProviderReference(Op op) {
        stub(op, 200, op.successBody);

        assertThat(op.callOn(provider)).isEqualTo(new ProviderResult.Succeeded(op.reference));
    }

    @Test
    void authorizeSendsAManualCaptureConfirmedPaymentIntentWithCredentialsAndIdempotencyKey() {
        stub(Op.AUTHORIZE, 200, Op.AUTHORIZE.successBody);

        Op.AUTHORIZE.callOn(provider);

        wm.verify(1, postRequestedFor(urlPathEqualTo("/v1/payment_intents"))
                .withHeader("Authorization", equalTo("Bearer " + API_KEY))
                .withHeader("Idempotency-Key", equalTo("idem-authorize"))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
                .withFormParam("amount", equalTo("1000"))
                .withFormParam("currency", equalTo("usd"))
                .withFormParam("capture_method", equalTo("manual"))
                .withFormParam("confirm", equalTo("true"))
                .withFormParam("payment_method", equalTo(PAYMENT_METHOD_TOKEN))
                .withFormParam("automatic_payment_methods[enabled]", equalTo("true"))
                .withFormParam("automatic_payment_methods[allow_redirects]", equalTo("never")));
    }

    @Test
    void refundSendsThePaymentIntentAndAmountWithItsOwnIdempotencyKey() {
        stub(Op.REFUND, 200, Op.REFUND.successBody);

        Op.REFUND.callOn(provider);

        wm.verify(1, postRequestedFor(urlPathEqualTo("/v1/refunds"))
                .withHeader("Authorization", equalTo("Bearer " + API_KEY))
                .withHeader("Idempotency-Key", equalTo("idem-refund"))
                .withFormParam("payment_intent", equalTo("pi_1"))
                .withFormParam("amount", equalTo("300")));
    }

    @ParameterizedTest
    @EnumSource(value = Op.class, names = {"CAPTURE", "CANCEL"})
    void bodylessCallsStillSendAFormContentTypeAndTheIdempotencyKey(Op op) {
        stub(op, 200, op.successBody);

        op.callOn(provider);

        // stripe-mock (and Stripe) answer 400 if the form Content-Type is missing, even with no parameters.
        wm.verify(1, postRequestedFor(urlPathEqualTo(op.path))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
                .withHeader("Idempotency-Key", containing("idem-")));
    }

    @Test
    void anAuthorizationThatNeedsFurtherActionIsDeclinedNotAssumedSuccessful() {
        stub(Op.AUTHORIZE, 200, "{\"id\":\"pi_1\",\"status\":\"requires_action\"}");

        assertThat(Op.AUTHORIZE.callOn(provider))
                .isInstanceOfSatisfying(ProviderResult.Declined.class, d -> assertThat(d.code())
                        .isEqualTo("payment_intent_requires_action"));
    }

    @Test
    void aCaptureThatDidNotReachSucceededIsDeclined() {
        stub(Op.CAPTURE, 200, "{\"id\":\"pi_1\",\"status\":\"requires_capture\"}");

        assertThat(Op.CAPTURE.callOn(provider)).isInstanceOf(ProviderResult.Declined.class);
    }

    @Test
    void aPendingRefundIsAcceptedAndAFailedOneIsDeclined() {
        stub(Op.REFUND, 200, "{\"id\":\"re_2\",\"status\":\"pending\"}");
        assertThat(Op.REFUND.callOn(provider)).isEqualTo(new ProviderResult.Succeeded("re_2"));

        stub(Op.REFUND, 200, "{\"id\":\"re_3\",\"status\":\"failed\"}");
        assertThat(Op.REFUND.callOn(provider))
                .isInstanceOfSatisfying(
                        ProviderResult.Declined.class, d -> assertThat(d.code()).isEqualTo("refund_failed"));
    }

    // ---------------- "already done" answers ----------------

    @Test
    void capturingSomethingAlreadyCapturedIsATypedDeclineNotARejection() {
        stub(Op.CAPTURE, 400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"payment_intent_unexpected_state\"}}");

        assertThat(Op.CAPTURE.callOn(provider))
                .isInstanceOfSatisfying(ProviderResult.Declined.class,
                        d -> assertThat(d.code()).isEqualTo(ProviderResult.Declined.ALREADY_CAPTURED));
    }

    @Test
    void refundingSomethingAlreadyFullyRefundedIsATypedDeclineNotARejection() {
        stub(Op.REFUND, 400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"charge_already_refunded\"}}");

        assertThat(Op.REFUND.callOn(provider))
                .isInstanceOfSatisfying(ProviderResult.Declined.class,
                        d -> assertThat(d.code()).isEqualTo(ProviderResult.Declined.ALREADY_REFUNDED));
    }

    @Test
    void theSameCodesOnTheWrongOperationRemainRejections() {
        // "unexpected state" while authorizing is not "already captured": it must not be reconciled away.
        stub(Op.AUTHORIZE, 400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"payment_intent_unexpected_state\"}}");
        stub(Op.REFUND, 400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"payment_intent_unexpected_state\"}}");

        assertThatThrownBy(() -> Op.AUTHORIZE.callOn(provider)).isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> Op.REFUND.callOn(provider)).isInstanceOf(ProviderRejectedException.class);
    }

    // ---------------- 4xx ----------------

    @ParameterizedTest(name = "{0}: card error (402) is a decline, not an error")
    @EnumSource(Op.class)
    void cardErrorIsADeclineCarryingTheDeclineCode(Op op) {
        stub(op, 402, "{\"error\":{\"type\":\"card_error\",\"code\":\"card_declined\","
                + "\"decline_code\":\"insufficient_funds\",\"message\":\"Your card has insufficient funds.\"}}");

        assertThat(op.callOn(provider))
                .isEqualTo(new ProviderResult.Declined("insufficient_funds", "Your card has insufficient funds."));
    }

    @Test
    void aDeclineWithoutADeclineCodeFallsBackToTheErrorCode() {
        stub(Op.AUTHORIZE, 402, "{\"error\":{\"type\":\"card_error\",\"code\":\"expired_card\",\"message\":\"Expired.\"}}");

        assertThat(Op.AUTHORIZE.callOn(provider)).isEqualTo(new ProviderResult.Declined("expired_card", "Expired."));
    }

    @Test
    void aDeclineWithAnUnreadableBodyIsStillADecline() {
        stub(Op.AUTHORIZE, 402, "<html>payment required</html>");

        assertThat(Op.AUTHORIZE.callOn(provider))
                .isInstanceOfSatisfying(
                        ProviderResult.Declined.class, d -> assertThat(d.code()).isEqualTo("declined"));
    }

    static Stream<Arguments> rejections() {
        return everyOpWith(400, 401, 403, 404);
    }

    @ParameterizedTest(name = "{0}: HTTP {1} is rejected, not retryable")
    @MethodSource("rejections")
    void otherClientErrorsAreRejectedAndNotRetryable(Op op, int status) {
        stub(op, status, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_missing\"}}");

        assertThatThrownBy(() -> op.callOn(provider))
                .isInstanceOfSatisfying(ProviderRejectedException.class, e -> {
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.httpStatus()).isEqualTo(status);
                    assertThat(e.errorCode()).isEqualTo("resource_missing");
                    assertThat(e.provider()).isEqualTo("stripe");
                });
        wm.verify(1, postRequestedFor(urlPathEqualTo(op.path))); // and it was not retried
    }

    @Test
    void aRejectionWithAnUnreadableBodyStillCarriesTheStatus() {
        stub(Op.CAPTURE, 400, "oops");

        assertThatThrownBy(() -> Op.CAPTURE.callOn(provider))
                .isInstanceOfSatisfying(ProviderRejectedException.class, e -> {
                    assertThat(e.httpStatus()).isEqualTo(400);
                    assertThat(e.errorCode()).isNull();
                });
    }

    static Stream<Arguments> retryableStatuses() {
        return everyOpWith(409, 429, 500, 502, 503, 504);
    }

    @ParameterizedTest(name = "{0}: HTTP {1} is transient")
    @MethodSource("retryableStatuses")
    void rateLimitingConflictsAndServerErrorsAreTransientAndNotRetriedByTheAdapter(Op op, int status) {
        stub(op, status, "<html>upstream trouble</html>");

        assertThatThrownBy(() -> op.callOn(provider))
                .isInstanceOfSatisfying(ProviderUnavailableException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    assertThat(e).hasMessageContaining("HTTP " + status);
                });
        // Retrying is the caller's decision (with the same idempotency key), never the adapter's.
        wm.verify(1, postRequestedFor(urlPathEqualTo(op.path)));
    }

    // ---------------- timeouts and broken connections ----------------

    @ParameterizedTest
    @EnumSource(Op.class)
    void aResponseSlowerThanTheReadTimeoutIsTransient(Op op) {
        wm.stubFor(post(urlPathEqualTo(op.path))
                .willReturn(aResponse().withStatus(200).withBody(op.successBody).withFixedDelay(SLOWER_THAN_TIMEOUT_MS)));

        // Had the timeout not fired, the slow 200 above would have come back as a Succeeded.
        assertThatThrownBy(() -> op.callOn(provider))
                .isInstanceOfSatisfying(ProviderUnavailableException.class, e -> {
                    assertThat(e.retryable()).isTrue();
                    // Which timer wins is a race inside the JDK client (see the CancellationException regression below).
                    assertThat(e.getMessage()).containsAnyOf("HttpTimeoutException", "read timeout");
                });
    }

    static Stream<Arguments> faults() {
        return everyOpWith(
                Fault.CONNECTION_RESET_BY_PEER,
                Fault.EMPTY_RESPONSE,
                Fault.MALFORMED_RESPONSE_CHUNK,
                Fault.RANDOM_DATA_THEN_CLOSE);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("faults")
    void aBrokenConnectionIsTransient(Op op, Fault fault) {
        wm.stubFor(post(urlPathEqualTo(op.path)).willReturn(aResponse().withFault(fault)));

        assertThatThrownBy(() -> op.callOn(provider))
                .isInstanceOfSatisfying(ProviderUnavailableException.class, e -> assertThat(e.retryable()).isTrue());
    }

    @ParameterizedTest
    @EnumSource(Op.class)
    void aRefusedConnectionIsTransient(Op op) throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        StripeProvider unreachable = providerFor("http://localhost:" + closedPort);

        assertThatThrownBy(() -> op.callOn(unreachable))
                .isInstanceOfSatisfying(ProviderUnavailableException.class, e -> assertThat(e.retryable()).isTrue());
    }

    static Stream<Arguments> unusableSuccessBodies() {
        return everyOpWith("", "not json at all", "{}", "{\"id\":\"pi_1\"}", "{\"status\":\"succeeded\"}");
    }

    @ParameterizedTest(name = "{0}: 200 with body [{1}]")
    @MethodSource("unusableSuccessBodies")
    void a2xxWithAnUnusableBodyIsTransientBecauseTheOutcomeIsUnknown(Op op, String body) {
        stub(op, 200, body);

        assertThatThrownBy(() -> op.callOn(provider)).isInstanceOf(ProviderUnavailableException.class);
    }

    // ---------------- secrets ----------------

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 500})
    void failuresNeverLeakTheTokenOrTheApiKey(int status) {
        // Real Stripe error messages can echo request data back, e.g. the payment method id.
        stub(Op.AUTHORIZE, status, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_missing\","
                + "\"message\":\"No such PaymentMethod: '" + PAYMENT_METHOD_TOKEN + "' (key " + API_KEY + ")\"}}");

        assertThatThrownBy(() -> Op.AUTHORIZE.callOn(provider)).satisfies(e -> {
            assertThat(e.getMessage()).doesNotContain(PAYMENT_METHOD_TOKEN).doesNotContain(API_KEY);
            assertThat(e.toString()).doesNotContain(PAYMENT_METHOD_TOKEN).doesNotContain(API_KEY);
        });
    }

    @Test
    void requestAndPropertiesToStringHideTheirSecrets() {
        var request = new AuthorizeRequest(PAYMENT_ID, AMOUNT, PAYMENT_METHOD_TOKEN, "idem-authorize");
        var properties = new StripeProperties(wm.baseUrl(), API_KEY, Duration.ofSeconds(1), READ_TIMEOUT);

        assertThat(request.toString()).doesNotContain(PAYMENT_METHOD_TOKEN);
        assertThat(properties.toString()).doesNotContain(API_KEY);
    }

    @Test
    void identifiesItselfAsStripe() {
        assertThat(provider.name()).isEqualTo("stripe");
    }

    /**
     * Regression: Spring's JDK-client read timeout can surface as a bare CancellationException instead of an
     * HttpTimeoutException (it depends on which of the two timers fires first). It must still be "provider
     * unavailable", never an unhandled error that the API turns into a 500.
     */
    @ParameterizedTest
    @EnumSource(Op.class)
    void aCancelledExchangeIsATransientFailureLikeAnyTimeout(Op op) {
        ClientHttpRequestFactory cancelling = (uri, method) -> {
            throw new java.util.concurrent.CancellationException();
        };
        StripeProvider provider = new StripeProvider(
                new StripeProperties("http://localhost:1", API_KEY, Duration.ofSeconds(2), READ_TIMEOUT),
                new ObjectMapper(),
                cancelling);

        assertThatThrownBy(() -> op.call.apply(provider)).isInstanceOf(ProviderUnavailableException.class);
    }
}
