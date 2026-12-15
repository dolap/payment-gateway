package com.paymentgateway.payment;

import static com.paymentgateway.payment.PaymentFixtures.AMOUNT;
import static com.paymentgateway.payment.PaymentFixtures.T1;
import static com.paymentgateway.payment.PaymentFixtures.paymentIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The reservation a capture or refund takes before it is sent to the provider. */
class PaymentPendingOperationTest {

    @Test
    void aCaptureIsReservedOnlyFromAuthorizedAndChangesNoStatusYet() {
        Payment p = paymentIn(PaymentStatus.AUTHORIZED);

        p.beginCapture();

        assertThat(p.pendingOperation()).isEqualTo("CAPTURE");
        assertThat(p.status()).as("the provider has not confirmed anything yet").isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void aCaptureThatCouldNeverApplyIsNotReserved() {
        for (PaymentStatus status : new PaymentStatus[] {
            PaymentStatus.CREATED, PaymentStatus.CAPTURED, PaymentStatus.REFUNDED, PaymentStatus.FAILED, PaymentStatus.CANCELED
        }) {
            Payment p = paymentIn(status);

            assertThatThrownBy(p::beginCapture).as("from %s", status).isInstanceOf(InvalidPaymentStateTransitionException.class);
            assertThat(p.pendingOperation()).isNull();
        }
    }

    @Test
    void aRefundIsReservedWithTheSameChecksAsApplyingIt() {
        Payment captured = paymentIn(PaymentStatus.CAPTURED);

        captured.beginRefund(Money.of(300, "USD"));

        assertThat(captured.pendingOperation()).isEqualTo("REFUND");
        assertThat(captured.refundedAmount().minorUnits()).as("nothing refunded until the provider confirms").isZero();

        assertThatThrownBy(() -> paymentIn(PaymentStatus.AUTHORIZED).beginRefund(Money.of(100, "USD")))
                .isInstanceOf(InvalidPaymentStateTransitionException.class);
        assertThatThrownBy(() -> paymentIn(PaymentStatus.CAPTURED).beginRefund(Money.of(1001, "USD")))
                .isInstanceOf(InvalidRefundException.class);
        assertThatThrownBy(() -> paymentIn(PaymentStatus.CAPTURED).beginRefund(Money.of(100, "EUR")))
                .isInstanceOf(PaymentDomainException.class);
    }

    @Test
    void theRemainingAmountIsWhatCountsWhenReserving() {
        Payment p = paymentIn(PaymentStatus.PARTIALLY_REFUNDED); // 300 of 1000 already refunded

        p.beginRefund(Money.of(700, "USD")); // exactly the remainder: fine
        p.abandonPendingOperation();

        assertThatThrownBy(() -> p.beginRefund(Money.of(701, "USD"))).isInstanceOf(InvalidRefundException.class);
    }

    @Test
    void onlyOneOperationCanBeOutstandingAtATime() {
        Payment p = paymentIn(PaymentStatus.CAPTURED);
        p.beginRefund(Money.of(300, "USD"));

        assertThatThrownBy(() -> p.beginRefund(Money.of(300, "USD")))
                .isInstanceOf(PaymentOperationInProgressException.class);
        assertThatThrownBy(p::beginCapture).isInstanceOf(PaymentOperationInProgressException.class);
        assertThat(p.pendingOperation()).as("the first reservation is untouched").isEqualTo("REFUND");
    }

    @Test
    void applyingTheOperationReleasesTheReservation() {
        Payment captured = paymentIn(PaymentStatus.AUTHORIZED);
        captured.beginCapture();
        captured.capture(T1);
        assertThat(captured.pendingOperation()).isNull();

        captured.beginRefund(AMOUNT);
        captured.refund(AMOUNT, T1);
        assertThat(captured.pendingOperation()).isNull();
        assertThat(captured.status()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void aDeclinedOperationReleasesTheReservationAndLeavesTheStateAlone() {
        Payment p = paymentIn(PaymentStatus.CAPTURED);
        p.beginRefund(Money.of(300, "USD"));

        p.abandonPendingOperation();

        assertThat(p.pendingOperation()).isNull();
        assertThat(p.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(p.refundedAmount().minorUnits()).isZero();
        p.beginRefund(Money.of(300, "USD")); // free to try again
    }
}
