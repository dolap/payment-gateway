package com.paymentgateway.payment;

import java.time.Instant;

/** Builds payments in a given status using only the real domain transitions (no reflection). */
final class PaymentFixtures {

    static final Instant T0 = Instant.parse("2026-12-15T10:00:00Z");
    static final Instant T1 = Instant.parse("2026-12-15T10:05:00Z");

    static final Money AMOUNT = Money.of(1000, "USD");
    static final String PROVIDER = "stripe";
    static final String REFERENCE = "pi_fixture";
    /** Refunded amount of a fixture in PARTIALLY_REFUNDED. */
    static final Money PARTIAL_REFUND = Money.of(300, "USD");

    private PaymentFixtures() {}

    static Payment paymentIn(PaymentStatus status) {
        Payment p = Payment.create(AMOUNT, PROVIDER, T0);
        switch (status) {
            case CREATED -> {}
            case AUTHORIZED -> p.authorize(REFERENCE, T0);
            case CAPTURED -> {
                p.authorize(REFERENCE, T0);
                p.capture(T0);
            }
            case PARTIALLY_REFUNDED -> {
                p.authorize(REFERENCE, T0);
                p.capture(T0);
                p.refund(PARTIAL_REFUND, T0);
            }
            case REFUNDED -> {
                p.authorize(REFERENCE, T0);
                p.capture(T0);
                p.refund(AMOUNT, T0);
            }
            case FAILED -> p.fail("card_declined", T0);
            case CANCELED -> p.cancel(T0);
        }
        if (p.status() != status) {
            throw new IllegalStateException("Fixture bug: wanted " + status + " but got " + p.status());
        }
        return p;
    }
}
