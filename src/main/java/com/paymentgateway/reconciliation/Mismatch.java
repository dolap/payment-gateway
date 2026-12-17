package com.paymentgateway.reconciliation;

import java.util.UUID;

/** @param paymentId null for {@link Type#MISSING_LOCALLY}: we have no such payment */
public record Mismatch(Type type, String provider, String reference, UUID paymentId, String detail) {

    public enum Type {
        /** We hold a payment under a provider reference the provider does not know. */
        MISSING_AT_PROVIDER,
        /** The provider holds a payment we have no record of (a lost response, or a payment made behind our back). */
        MISSING_LOCALLY,
        /** Both know it, but disagree on its state (e.g. we say AUTHORIZED, it says CAPTURED). */
        STATUS_MISMATCH,
        /** Amount or currency differ. */
        AMOUNT_MISMATCH,
        /** The total refunded differs. */
        REFUND_MISMATCH
    }
}
