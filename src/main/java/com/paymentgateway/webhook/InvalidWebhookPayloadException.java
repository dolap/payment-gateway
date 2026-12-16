package com.paymentgateway.webhook;

/** Correctly signed, but not an event we can read: a bug on the provider's side. */
public class InvalidWebhookPayloadException extends RuntimeException {

    public InvalidWebhookPayloadException(String message) {
        super(message);
    }
}
