package com.paymentgateway.provider;

import java.util.Objects;

/** The provider's definite answer to an operation. See {@link PaymentProvider} for failures. */
public sealed interface ProviderResult {

    /**
     * @param providerReference the provider's id for the object this operation created or acted on
     *     (a payment-intent id after authorize, a refund id after refund). Needed for later operations.
     */
    record Succeeded(String providerReference) implements ProviderResult {
        public Succeeded {
            Objects.requireNonNull(providerReference, "providerReference");
        }
    }

    /**
     * @param code machine-readable reason from the provider (e.g. {@code card_declined})
     * @param message human-readable explanation; safe to show, contains no sensitive data
     */
    record Declined(String code, String message) implements ProviderResult {

        /** The provider reports the payment is already captured: our state is behind its. */
        public static final String ALREADY_CAPTURED = "already_captured";

        /** The provider reports the payment is already fully refunded. */
        public static final String ALREADY_REFUNDED = "already_refunded";

        public Declined {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }
}
