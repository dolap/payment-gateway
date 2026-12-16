package com.paymentgateway.provider;

/**
 * Port to an external payment provider (adapter pattern). The rest of the gateway only ever sees this
 * interface, so providers can be added, swapped or routed between without touching payment logic.
 *
 * <h2>Outcomes</h2>
 * <ul>
 *   <li>A <b>business outcome</b> is returned as a {@link ProviderResult}: {@code Succeeded}, or
 *       {@code Declined} (the provider understood the request and said no, e.g. insufficient funds).
 *       A decline is normal, not an error.</li>
 *   <li>A <b>technical failure</b> is thrown as a {@link ProviderException}:
 *       <ul>
 *         <li>{@link ProviderUnavailableException} - timeouts, connection errors, 5xx, rate limiting.
 *             <b>The outcome may be unknown</b> (the provider may have acted before the connection
 *             dropped). Retrying is safe <i>only because</i> every request carries an idempotency key
 *             that the provider honours.</li>
 *         <li>{@link ProviderRejectedException} - the provider refused the request itself (bad
 *             request, bad credentials, unknown reference). Retrying the same request cannot
 *             help; it indicates a bug or misconfiguration on our side.</li>
 *       </ul></li>
 * </ul>
 *
 * <h2>Idempotency keys</h2>
 * Every request carries an {@code idempotencyKey}, which the adapter must transmit in the provider's own
 * mechanism so the provider deduplicates repeated calls: Stripe's {@code Idempotency-Key} header today,
 * PayPal's {@code PayPal-Request-Id} header for a PayPal adapter. The gateway passes the client's own
 * Idempotency-Key unchanged, and keeps it stable across every retry and recovery of one request. That
 * stability is what guarantees a retry can never create a second charge.
 *
 * <p>Implementations make <b>one attempt</b> and do not retry on their own. Retries, circuit breaking
 * and time limits are a cross-cutting concern applied around providers, not inside each adapter.
 *
 * <p>Implementations must never log or expose card data, payment-method tokens or credentials.
 */
public interface PaymentProvider {

    /** Stable identifier used in routing configuration and stored alongside payments, e.g. "stripe". */
    String name();

    /**
     * Whether the provider honours the idempotency key: a repeated request with the same key returns the
     * original outcome instead of acting again. <b>Only then may the gateway retry a request</b>, because
     * a retry after a timeout may repeat a call that already took effect. Defaults to false, so a new
     * provider is never retried until someone has confirmed it deduplicates.
     */
    default boolean deduplicatesByIdempotencyKey() {
        return false;
    }

    /** Reserves the funds without capturing them. */
    ProviderResult authorize(AuthorizeRequest request);

    /** Captures a previously authorized payment in full. */
    ProviderResult capture(CaptureRequest request);

    /** Releases an authorization that has not been captured. */
    ProviderResult cancel(CancelRequest request);

    /** Refunds part or all of a captured payment. */
    ProviderResult refund(RefundRequest request);
}
