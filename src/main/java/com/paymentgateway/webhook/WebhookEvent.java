package com.paymentgateway.webhook;

import java.time.Instant;

/**
 * A provider event, normalised. {@code paymentReference} is the provider's id for the payment, which is
 * what we stored as the payment's provider reference when it was authorized.
 *
 * @param failureCode only for failure events
 */
record WebhookEvent(
        String provider,
        String id,
        String type,
        String paymentReference,
        String failureCode,
        Instant occurredAt,
        String payload) {

    static final String CAPTURED = "payment.captured";
    static final String FAILED = "payment.failed";
}
