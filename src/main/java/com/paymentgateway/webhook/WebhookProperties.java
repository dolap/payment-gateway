package com.paymentgateway.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param parkTtl how long an event that cannot be applied yet (payment unknown) is retried before it is
 *     given up on and flagged for a human
 */
@ConfigurationProperties("gateway.webhooks")
public record WebhookProperties(FakeBank fakeBank, @DefaultValue("24h") Duration parkTtl) {

    /**
     * @param secret shared HMAC secret, from the environment only (FAKE_BANK_WEBHOOK_SECRET)
     * @param tolerance how far the signed timestamp may be from our clock, in either direction
     */
    public record FakeBank(String secret, @DefaultValue("5m") Duration tolerance) {

        public FakeBank {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException(
                        "gateway.webhooks.fake-bank.secret must be set (env FAKE_BANK_WEBHOOK_SECRET)");
            }
            if (tolerance.isNegative() || tolerance.isZero()) {
                throw new IllegalArgumentException("gateway.webhooks.fake-bank.tolerance must be positive");
            }
        }

        @Override
        public String toString() {
            return "FakeBank[secret=****, tolerance=" + tolerance + "]"; // never print the secret
        }
    }

    public WebhookProperties {
        if (fakeBank == null) {
            throw new IllegalArgumentException(
                    "gateway.webhooks.fake-bank.secret must be set (env FAKE_BANK_WEBHOOK_SECRET)");
        }
        if (parkTtl.isNegative() || parkTtl.isZero()) {
            throw new IllegalArgumentException("gateway.webhooks.park-ttl must be positive");
        }
    }
}
