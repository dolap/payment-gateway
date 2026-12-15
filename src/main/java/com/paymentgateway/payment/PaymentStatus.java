package com.paymentgateway.payment;

import java.util.EnumSet;
import java.util.Set;

/**
 * Payment lifecycle. The legal transitions live here, in one place, so the whole state machine
 * can be read (and tested) as a table:
 *
 * <pre>
 * CREATED            -> AUTHORIZED, FAILED, CANCELED
 * AUTHORIZED         -> CAPTURED, FAILED, CANCELED
 * CAPTURED           -> PARTIALLY_REFUNDED, REFUNDED
 * PARTIALLY_REFUNDED -> PARTIALLY_REFUNDED, REFUNDED
 * REFUNDED, FAILED, CANCELED -> (terminal)
 * </pre>
 *
 * <p>FAILED / CANCELED are reachable only before money has been captured: after capture the way
 * back is a refund, never a cancel. FAILED, CANCELED and REFUNDED are terminal.
 */
public enum PaymentStatus {
    CREATED,
    AUTHORIZED,
    CAPTURED,
    PARTIALLY_REFUNDED,
    REFUNDED,
    FAILED,
    CANCELED;

    public Set<PaymentStatus> allowedTargets() {
        return switch (this) {
            case CREATED -> EnumSet.of(AUTHORIZED, FAILED, CANCELED);
            case AUTHORIZED -> EnumSet.of(CAPTURED, FAILED, CANCELED);
            case CAPTURED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            // A further partial refund keeps the status, so PARTIALLY_REFUNDED -> itself is legal.
            case PARTIALLY_REFUNDED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            case REFUNDED, FAILED, CANCELED -> EnumSet.noneOf(PaymentStatus.class);
        };
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return allowedTargets().contains(target);
    }

    public boolean isTerminal() {
        return allowedTargets().isEmpty();
    }
}
