package com.paymentgateway.webhook;

/** What happened to a delivery. All of them are acknowledged with 200: the provider has nothing to resend. */
public enum WebhookOutcome {
    /** Changed the payment. */
    APPLIED,
    /** Understood, but there is nothing to do (already in that state, stale, or an event type we do not handle). */
    IGNORED,
    /** Cannot be applied yet; kept and retried until it can, or until it expires. */
    PARKED,
    /** An event with this id was already received. */
    DUPLICATE
}
