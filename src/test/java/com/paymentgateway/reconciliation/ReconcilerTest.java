package com.paymentgateway.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.payment.PaymentStatus;
import com.paymentgateway.reconciliation.Mismatch.Type;
import com.paymentgateway.reconciliation.ReportedPayment.Status;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReconcilerTest {

    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final Instant SETTLED = NOW.minusSeconds(300); // grace: 5 minutes
    private static final Instant OLD = NOW.minusSeconds(3600);

    private static OurPayment ours(String ref, PaymentStatus status, long amount, long refunded) {
        return new OurPayment(UUID.randomUUID(), ref, status, amount, "EUR", refunded, false, OLD);
    }

    private static ReportedPayment theirs(String ref, Status status, long amount, long refunded) {
        return new ReportedPayment(ref, status, amount, "EUR", refunded, OLD, OLD);
    }

    private static List<Mismatch> compare(List<OurPayment> o, List<ReportedPayment> t) {
        return Reconciler.compare("fake-bank", o, t, SETTLED, ref -> false);
    }

    private static List<Type> types(List<Mismatch> m) {
        return m.stream().map(Mismatch::type).toList();
    }

    @Test
    void agreeingBooksProduceNothing() {
        var found = compare(
                List.of(ours("a", PaymentStatus.AUTHORIZED, 1000, 0), ours("b", PaymentStatus.CAPTURED, 1000, 0),
                        ours("c", PaymentStatus.PARTIALLY_REFUNDED, 1000, 300), ours("d", PaymentStatus.REFUNDED, 1000, 1000),
                        ours("e", PaymentStatus.CANCELED, 1000, 0), ours("f", PaymentStatus.FAILED, 1000, 0)),
                List.of(theirs("a", Status.AUTHORIZED, 1000, 0), theirs("b", Status.CAPTURED, 1000, 0),
                        theirs("c", Status.CAPTURED, 1000, 300), theirs("d", Status.CAPTURED, 1000, 1000),
                        theirs("e", Status.CANCELED, 1000, 0), theirs("f", Status.FAILED, 1000, 0)));
        assertThat(found).isEmpty();
    }

    @Test
    void aPaymentTheProviderDoesNotKnowIsMissingAtProvider() {
        var found = compare(List.of(ours("a", PaymentStatus.CAPTURED, 1000, 0)), List.of());
        assertThat(types(found)).containsExactly(Type.MISSING_AT_PROVIDER);
        assertThat(found.get(0).paymentId()).isNotNull();
    }

    @Test
    void aProviderPaymentWeDoNotKnowIsMissingLocally() {
        var found = compare(List.of(), List.of(theirs("ghost", Status.CAPTURED, 1000, 0)));
        assertThat(types(found)).containsExactly(Type.MISSING_LOCALLY);
        assertThat(found.get(0).paymentId()).isNull();
    }

    @Test
    void aProviderPaymentWeHoldOutsideTheWindowIsNotMissingLocally() {
        var found = Reconciler.compare("fake-bank", List.of(), List.of(theirs("old", Status.CAPTURED, 1000, 0)),
                SETTLED, ref -> ref.equals("old"));
        assertThat(found).isEmpty();
    }

    @Test
    void differentStatusesAreFlaggedOnceWithoutFollowOnNoise() {
        var found = compare(List.of(ours("a", PaymentStatus.AUTHORIZED, 1000, 0)),
                List.of(theirs("a", Status.CAPTURED, 999, 50)));
        assertThat(types(found)).containsExactly(Type.STATUS_MISMATCH);
    }

    @Test
    void differentAmountOrCurrencyIsFlagged() {
        var amount = compare(List.of(ours("a", PaymentStatus.CAPTURED, 1000, 0)), List.of(theirs("a", Status.CAPTURED, 900, 0)));
        var currency = compare(List.of(ours("a", PaymentStatus.CAPTURED, 1000, 0)),
                List.of(new ReportedPayment("a", Status.CAPTURED, 1000, "USD", 0, OLD, OLD)));
        assertThat(types(amount)).containsExactly(Type.AMOUNT_MISMATCH);
        assertThat(types(currency)).containsExactly(Type.AMOUNT_MISMATCH);
    }

    @Test
    void differentRefundTotalsAreFlagged() {
        var found = compare(List.of(ours("a", PaymentStatus.PARTIALLY_REFUNDED, 1000, 300)),
                List.of(theirs("a", Status.CAPTURED, 1000, 400)));
        assertThat(types(found)).containsExactly(Type.REFUND_MISMATCH);
    }

    @Test
    void aPaymentWithAnOperationAwaitingTheProviderIsSkipped() {
        var pending = new OurPayment(UUID.randomUUID(), "a", PaymentStatus.AUTHORIZED, 1000, "EUR", 0, true, OLD);
        assertThat(compare(List.of(pending), List.of(theirs("a", Status.CAPTURED, 1000, 0)))).isEmpty();
    }

    @Test
    void aPaymentChangedWithinTheGraceIsSkippedOnEitherSide() {
        Instant recent = NOW.minusSeconds(10);
        var freshOurs = new OurPayment(UUID.randomUUID(), "a", PaymentStatus.AUTHORIZED, 1000, "EUR", 0, false, recent);
        var freshTheirs = new ReportedPayment("b", Status.CAPTURED, 1000, "EUR", 0, OLD, recent);

        assertThat(compare(List.of(freshOurs), List.of())).as("ours is still settling").isEmpty();
        assertThat(compare(List.of(ours("b", PaymentStatus.AUTHORIZED, 1000, 0)), List.of(freshTheirs)))
                .as("theirs is still settling").isEmpty();
        assertThat(compare(List.of(), List.of(freshTheirs))).as("a brand-new provider payment may just be our create in flight").isEmpty();
    }

    @Test
    void severalProblemsAreAllReported() {
        var found = compare(
                List.of(ours("a", PaymentStatus.CAPTURED, 1000, 0), ours("b", PaymentStatus.CAPTURED, 1000, 0)),
                List.of(theirs("a", Status.AUTHORIZED, 1000, 0), theirs("ghost", Status.CAPTURED, 5, 0)));
        assertThat(types(found)).containsExactlyInAnyOrder(Type.STATUS_MISMATCH, Type.MISSING_AT_PROVIDER, Type.MISSING_LOCALLY);
    }
}
