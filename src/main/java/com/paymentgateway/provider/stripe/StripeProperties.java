package com.paymentgateway.provider.stripe;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param baseUrl stripe-mock locally ({@code http://localhost:12111}) or {@code https://api.stripe.com}
 *     for Stripe test mode
 * @param apiKey secret key, from the environment only. stripe-mock accepts any {@code sk_test_...} value.
 */
@ConfigurationProperties("gateway.providers.stripe")
public record StripeProperties(
        @DefaultValue("http://localhost:12111") String baseUrl,
        String apiKey,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("10s") Duration readTimeout) {

    public StripeProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("gateway.providers.stripe.base-url must be set");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("gateway.providers.stripe.api-key must be set (env STRIPE_API_KEY)");
        }
        if (connectTimeout.isNegative() || connectTimeout.isZero() || readTimeout.isNegative() || readTimeout.isZero()) {
            throw new IllegalArgumentException("Stripe timeouts must be positive");
        }
    }

    /** Never print the key. */
    @Override
    public String toString() {
        return "StripeProperties[baseUrl=" + baseUrl + ", apiKey=***, connectTimeout=" + connectTimeout
                + ", readTimeout=" + readTimeout + "]";
    }
}
