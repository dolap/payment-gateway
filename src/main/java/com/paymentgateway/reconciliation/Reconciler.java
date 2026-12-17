package com.paymentgateway.reconciliation;

import com.paymentgateway.payment.PaymentStatus;
import com.paymentgateway.reconciliation.Mismatch.Type;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The comparison itself, free of I/O so every rule is a plain unit test.
 *
 * <p>Things still moving are skipped, not flagged: a payment with a capture/refund awaiting the provider, or
 * changed (on either side) after {@code settledBefore}. Reconciling a payment mid-flight would report a
 * difference that fixes itself a second later, and teach people to ignore the flags.
 */
final class Reconciler {

    private Reconciler() {}

    /**
     * @param existsLocally whether we have a payment with this provider reference at all, whatever its age:
     *     a provider entry outside our look-back window is not "missing locally"
     */
    static List<Mismatch> compare(
            String provider,
            List<OurPayment> ours,
            List<ReportedPayment> theirs,
            Instant settledBefore,
            Predicate<String> existsLocally) {
        List<Mismatch> found = new ArrayList<>();
        Map<String, ReportedPayment> theirsByRef = new HashMap<>();
        theirs.forEach(t -> theirsByRef.put(t.reference(), t));
        Map<String, OurPayment> oursByRef = new HashMap<>();
        ours.forEach(o -> oursByRef.put(o.reference(), o));

        for (OurPayment ourPayment : ours) {
            if (ourPayment.operationPending() || ourPayment.updatedAt().isAfter(settledBefore)) {
                continue;
            }
            ReportedPayment theirPayment = theirsByRef.get(ourPayment.reference());
            if (theirPayment == null) {
                found.add(new Mismatch(Type.MISSING_AT_PROVIDER, provider, ourPayment.reference(), ourPayment.id(),
                        "We have this payment as " + ourPayment.status() + " but the provider's report does not list it"));
            } else if (!theirPayment.updatedAt().isAfter(settledBefore)) {
                found.addAll(compareOne(provider, ourPayment, theirPayment));
            }
        }
        for (ReportedPayment theirPayment : theirs) {
            if (!oursByRef.containsKey(theirPayment.reference())
                    && !theirPayment.updatedAt().isAfter(settledBefore)
                    && !existsLocally.test(theirPayment.reference())) {
                found.add(new Mismatch(Type.MISSING_LOCALLY, provider, theirPayment.reference(), null,
                        "The provider reports this payment as " + theirPayment.status() + " but we have no record of it"));
            }
        }
        return found;
    }

    private static List<Mismatch> compareOne(String provider, OurPayment ours, ReportedPayment theirs) {
        List<Mismatch> found = new ArrayList<>();
        ReportedPayment.Status expected = providerViewOf(ours.status());
        if (expected != theirs.status()) {
            found.add(new Mismatch(Type.STATUS_MISMATCH, provider, ours.reference(), ours.id(),
                    "We say " + ours.status() + " (provider would say " + expected + "), the provider says " + theirs.status()));
            return found; // the rest follows from a different state; one flag is enough
        }
        if (ours.amountMinor() != theirs.amountMinor() || !ours.currency().equals(theirs.currency())) {
            found.add(new Mismatch(Type.AMOUNT_MISMATCH, provider, ours.reference(), ours.id(),
                    "We say " + ours.amountMinor() + " " + ours.currency() + ", the provider says "
                            + theirs.amountMinor() + " " + theirs.currency()));
        }
        if (ours.refundedMinor() != theirs.refundedMinor()) {
            found.add(new Mismatch(Type.REFUND_MISMATCH, provider, ours.reference(), ours.id(),
                    "We have refunded " + ours.refundedMinor() + ", the provider says " + theirs.refundedMinor()));
        }
        return found;
    }

    /** Refunds do not change the provider's status: the payment stays captured, with a refunded amount. */
    static ReportedPayment.Status providerViewOf(PaymentStatus status) {
        return switch (status) {
            case CREATED, AUTHORIZED -> ReportedPayment.Status.AUTHORIZED;
            case CAPTURED, PARTIALLY_REFUNDED, REFUNDED -> ReportedPayment.Status.CAPTURED;
            case CANCELED -> ReportedPayment.Status.CANCELED;
            case FAILED -> ReportedPayment.Status.FAILED;
        };
    }
}
