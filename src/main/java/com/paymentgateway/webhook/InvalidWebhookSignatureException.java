package com.paymentgateway.webhook;

/** The delivery is not provably from the provider. The reason is for our logs; the sender is told nothing. */
public class InvalidWebhookSignatureException extends RuntimeException {

    private final WebhookSignature.Result reason;

    public InvalidWebhookSignatureException(WebhookSignature.Result reason) {
        super("Webhook signature rejected: " + reason);
        this.reason = reason;
    }

    public WebhookSignature.Result reason() {
        return reason;
    }
}
