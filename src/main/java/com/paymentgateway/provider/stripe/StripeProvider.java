package com.paymentgateway.provider.stripe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CancelRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.provider.RefundRequest;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * Stripe adapter over PaymentIntents (manual capture) and Refunds. Talks to stripe-mock locally or to
 * real Stripe test mode: only {@code gateway.providers.stripe.base-url} and the key differ.
 *
 * <h2>Mapping</h2>
 * <pre>
 * 2xx                      -> Succeeded, or Declined if the object is not in the expected status
 * 402                      -> Declined (Stripe's "request failed", e.g. card_declined)
 * 409, 429, 5xx            -> ProviderUnavailableException (retryable)
 * timeout / IO / bad body  -> ProviderUnavailableException (retryable)
 * other 4xx                -> ProviderRejectedException   (not retryable)
 * </pre>
 *
 * <p>One attempt per call; no retries here (see {@link PaymentProvider}). Every request carries an
 * {@code Idempotency-Key}, which is what makes a caller's retry after a timeout safe.
 */
@Component
@EnableConfigurationProperties(StripeProperties.class)
public class StripeProvider implements PaymentProvider {

    public static final String NAME = "stripe";

    private static final Logger log = LoggerFactory.getLogger(StripeProvider.class);
    private static final int MAX_BODY_BYTES = 1 << 20;

    private final RestClient client;
    private final ObjectMapper mapper;

    @Autowired
    public StripeProvider(StripeProperties properties, ObjectMapper mapper) {
        this(properties, mapper, defaultRequestFactory(properties));
    }

    /** For tests that need to control how the HTTP exchange itself fails. */
    StripeProvider(StripeProperties properties, ObjectMapper mapper, ClientHttpRequestFactory requestFactory) {
        this.mapper = mapper;
        this.client = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey())
                .build();
    }

    private static ClientHttpRequestFactory defaultRequestFactory(StripeProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                // Plain HTTP/1.1: no h2c upgrade negotiation against stripe-mock or proxies.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        return requestFactory;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** Stripe returns the original response for a repeated Idempotency-Key, so retrying is safe. */
    @Override
    public boolean deduplicatesByIdempotencyKey() {
        return true;
    }

    @Override
    public ProviderResult authorize(AuthorizeRequest request) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("amount", Long.toString(request.amount().minorUnits()));
        form.add("currency", request.amount().currency().getCurrencyCode().toLowerCase(Locale.ROOT));
        form.add("capture_method", "manual"); // authorize now, capture later
        form.add("confirm", "true");
        form.add("payment_method", request.paymentMethodToken());
        form.add("automatic_payment_methods[enabled]", "true");
        form.add("automatic_payment_methods[allow_redirects]", "never"); // no redirect-based methods server-side
        return execute(
                "authorize",
                request.idempotencyKey(),
                form,
                json -> intentOutcome(json, "requires_capture"),
                "/v1/payment_intents");
    }

    @Override
    public ProviderResult capture(CaptureRequest request) {
        return execute(
                "capture",
                request.idempotencyKey(),
                new LinkedMultiValueMap<>(),
                json -> intentOutcome(json, "succeeded"),
                "/v1/payment_intents/{id}/capture",
                request.providerReference());
    }

    @Override
    public ProviderResult cancel(CancelRequest request) {
        return execute(
                "cancel",
                request.idempotencyKey(),
                new LinkedMultiValueMap<>(),
                json -> intentOutcome(json, "canceled"),
                "/v1/payment_intents/{id}/cancel",
                request.providerReference());
    }

    @Override
    public ProviderResult refund(RefundRequest request) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("payment_intent", request.providerReference());
        form.add("amount", Long.toString(request.amount().minorUnits()));
        return execute("refund", request.idempotencyKey(), form, this::refundOutcome, "/v1/refunds");
    }

    // ---- response interpretation ----

    private ProviderResult intentOutcome(JsonNode json, String expectedStatus) {
        String id = requiredText(json, "id");
        String status = requiredText(json, "status");
        if (status.equals(expectedStatus)) {
            return new ProviderResult.Succeeded(id);
        }
        // The call worked but the intent is not where we need it (e.g. requires_action). Definite, not transient.
        return new ProviderResult.Declined("payment_intent_" + status, "Payment intent is in status " + status);
    }

    private ProviderResult refundOutcome(JsonNode json) {
        String id = requiredText(json, "id");
        String status = requiredText(json, "status");
        // "pending" is a refund Stripe has accepted and is still settling.
        if (Set.of("succeeded", "pending").contains(status)) {
            return new ProviderResult.Succeeded(id);
        }
        return new ProviderResult.Declined("refund_" + status, "Refund is in status " + status);
    }

    private ProviderResult declined(Raw raw) {
        JsonNode error = parseOrNull(raw.body()).path("error");
        String code = firstNonBlank(error.path("decline_code").asText(null), error.path("code").asText(null));
        String message = error.path("message").asText(null);
        return new ProviderResult.Declined(
                code != null ? code : "declined", message != null ? message : "The provider declined the request");
    }

    // ---- transport ----

    private ProviderResult execute(
            String operation,
            String idempotencyKey,
            MultiValueMap<String, String> form,
            Function<JsonNode, ProviderResult> onSuccess,
            String pathTemplate,
            Object... uriVariables) {
        Raw raw = send(operation, idempotencyKey, form, pathTemplate, uriVariables);
        int status = raw.status();
        log.debug("stripe {} -> HTTP {}", operation, status);

        if (status >= 200 && status < 300) {
            JsonNode json = parseOrNull(raw.body());
            if (json.isMissingNode()) {
                throw new ProviderUnavailableException(NAME, operation + " returned an unreadable response (HTTP " + status + ")");
            }
            return onSuccess.apply(json);
        }
        if (status == 402) {
            return declined(raw);
        }
        if (status == 409 || status == 429 || status >= 500) {
            throw new ProviderUnavailableException(NAME, operation + " failed with HTTP " + status);
        }
        String stripeCode = parseOrNull(raw.body()).path("error").path("code").asText(null);
        ProviderResult alreadyDone = alreadyDone(operation, status, stripeCode);
        if (alreadyDone != null) {
            return alreadyDone;
        }
        String errorCode = firstNonBlank(
                stripeCode, parseOrNull(raw.body()).path("error").path("type").asText(null));
        throw new ProviderRejectedException(
                NAME, operation + " rejected with HTTP " + status + (errorCode != null ? " (" + errorCode + ")" : ""),
                status, errorCode);
    }

    /**
     * Stripe answers 400 when the object has already moved on: a capture of something already captured,
     * a refund of something already fully refunded. That is a definite, meaningful answer about the
     * payment's state, not a malformed request, so it is reported as a typed decline the caller can
     * reconcile rather than as a rejection.
     */
    private static ProviderResult alreadyDone(String operation, int status, String stripeCode) {
        if (status != 400 || stripeCode == null) {
            return null;
        }
        if (operation.equals("capture")
                && (stripeCode.equals("charge_already_captured") || stripeCode.equals("payment_intent_unexpected_state"))) {
            return new ProviderResult.Declined(ProviderResult.Declined.ALREADY_CAPTURED, "The payment is already captured");
        }
        if (operation.equals("refund") && stripeCode.equals("charge_already_refunded")) {
            return new ProviderResult.Declined(ProviderResult.Declined.ALREADY_REFUNDED, "The payment is already fully refunded");
        }
        return null;
    }

    private Raw send(
            String operation,
            String idempotencyKey,
            MultiValueMap<String, String> form,
            String pathTemplate,
            Object[] uriVariables) {
        try {
            return client.post()
                    .uri(pathTemplate, uriVariables)
                    .header("Idempotency-Key", idempotencyKey)
                    // Stripe requires a form content type even when there are no parameters.
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .exchange((req, res) -> new Raw(
                            res.getStatusCode().value(),
                            new String(res.getBody().readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8)));
        } catch (ResourceAccessException e) {
            // Timeouts, refused/reset connections, malformed HTTP. Name the failure type, not its text.
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(e);
            throw new ProviderUnavailableException(
                    NAME, operation + " failed: " + cause.getClass().getSimpleName(), e);
        } catch (CancellationException e) {
            // Spring's JDK-client read timeout cancels its own future, and when it wins the race against the
            // client's HttpTimeoutException that cancellation escapes UNWRAPPED. It is still a timeout: the
            // outcome is unknown. Left alone it surfaced as an HTTP 500 instead of a retryable 503.
            throw new ProviderUnavailableException(NAME, operation + " failed: read timeout (cancelled)", e);
        }
    }

    private JsonNode parseOrNull(String body) {
        if (body == null || body.isBlank()) {
            return MissingNode.getInstance();
        }
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            return MissingNode.getInstance();
        }
    }

    private static String requiredText(JsonNode json, String field) {
        String value = json.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new ProviderUnavailableException(NAME, "response is missing '" + field + "'");
        }
        return value;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b != null && !b.isBlank() ? b : null;
    }

    private record Raw(int status, String body) {}
}
