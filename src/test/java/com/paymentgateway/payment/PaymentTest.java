package com.paymentgateway.payment;

import static com.paymentgateway.payment.PaymentFixtures.AMOUNT;
import static com.paymentgateway.payment.PaymentFixtures.PARTIAL_REFUND;
import static com.paymentgateway.payment.PaymentFixtures.T0;
import static com.paymentgateway.payment.PaymentFixtures.T1;
import static com.paymentgateway.payment.PaymentFixtures.paymentIn;
import static com.paymentgateway.payment.PaymentStatus.AUTHORIZED;
import static com.paymentgateway.payment.PaymentStatus.CANCELED;
import static com.paymentgateway.payment.PaymentStatus.CAPTURED;
import static com.paymentgateway.payment.PaymentStatus.CREATED;
import static com.paymentgateway.payment.PaymentStatus.FAILED;
import static com.paymentgateway.payment.PaymentStatus.PARTIALLY_REFUNDED;
import static com.paymentgateway.payment.PaymentStatus.REFUNDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PaymentTest {

    /** Every mutating operation, with the statuses it is valid from and where it ends up. */
    enum Action {
        AUTHORIZE(p -> p.authorize("pi_new", T1), Map.of(CREATED, AUTHORIZED)),
        CAPTURE(p -> p.capture(T1), Map.of(AUTHORIZED, CAPTURED)),
        CANCEL(p -> p.cancel(T1), Map.of(CREATED, CANCELED, AUTHORIZED, CANCELED)),
        FAIL(p -> p.fail("provider_timeout", T1), Map.of(CREATED, FAILED, AUTHORIZED, FAILED)),
        REFUND_PART(
                p -> p.refund(Money.of(100, "USD"), T1),
                Map.of(CAPTURED, PARTIALLY_REFUNDED, PARTIALLY_REFUNDED, PARTIALLY_REFUNDED)),
        REFUND_REMAINDER(
                p -> p.refund(p.amount().subtract(p.refundedAmount()), T1),
                Map.of(CAPTURED, REFUNDED, PARTIALLY_REFUNDED, REFUNDED));

        final Consumer<Payment> apply;
        final Map<PaymentStatus, PaymentStatus> validFrom;

        Action(Consumer<Payment> apply, Map<PaymentStatus, PaymentStatus> validFrom) {
            this.apply = apply;
            this.validFrom = validFrom;
        }
    }

    /** All 7 statuses x 6 actions: 42 combinations, each either a legal move or a rejected one. */
    static Stream<Arguments> everyStatusAndAction() {
        return EnumSet.allOf(PaymentStatus.class).stream()
                .flatMap(status -> EnumSet.allOf(Action.class).stream().map(action -> Arguments.of(status, action)));
    }

    @ParameterizedTest(name = "{1} from {0}")
    @MethodSource("everyStatusAndAction")
    void everyActionFromEveryStatusIsEitherAppliedOrRejected(PaymentStatus start, Action action) {
        Payment payment = paymentIn(start);
        Money refundedBefore = payment.refundedAmount();
        var expected = action.validFrom.get(start);

        if (expected != null) {
            action.apply.accept(payment);

            assertThat(payment.status()).isEqualTo(expected);
            assertThat(payment.updatedAt()).isEqualTo(T1);
        } else {
            assertThatThrownBy(() -> action.apply.accept(payment))
                    .isInstanceOf(InvalidPaymentStateTransitionException.class)
                    .hasMessageContaining(start.name());

            // A rejected call must leave the payment completely untouched.
            assertThat(payment.status()).isEqualTo(start);
            assertThat(payment.updatedAt()).isEqualTo(T0);
            assertThat(payment.refundedAmount()).isEqualTo(refundedBefore);
        }
    }

    @Test
    void rejectedTransitionReportsPaymentAndBothStatuses() {
        Payment payment = paymentIn(CREATED);

        assertThatThrownBy(() -> payment.capture(T1))
                .isInstanceOfSatisfying(InvalidPaymentStateTransitionException.class, e -> {
                    assertThat(e.paymentId()).isEqualTo(payment.id());
                    assertThat(e.from()).isEqualTo(CREATED);
                    assertThat(e.to()).isEqualTo(CAPTURED);
                });
    }

    @Nested
    class Creation {

        @Test
        void startsCreatedWithNothingRefunded() {
            Payment p = Payment.create(AMOUNT, "stripe", T0);

            assertThat(p.id()).isNotNull();
            assertThat(p.status()).isEqualTo(CREATED);
            assertThat(p.amount()).isEqualTo(AMOUNT);
            assertThat(p.provider()).isEqualTo("stripe");
            assertThat(p.providerReference()).isNull();
            assertThat(p.refundedAmount()).isEqualTo(Money.of(0, "USD"));
            assertThat(p.failureReason()).isNull();
            assertThat(p.createdAt()).isEqualTo(T0);
            assertThat(p.updatedAt()).isEqualTo(T0);
        }

        @Test
        void eachPaymentGetsItsOwnId() {
            assertThat(Payment.create(AMOUNT, "stripe", T0).id())
                    .isNotEqualTo(Payment.create(AMOUNT, "stripe", T0).id());
        }

        @Test
        void rejectsZeroAmount() {
            assertThatThrownBy(() -> Payment.create(Money.of(0, "USD"), "stripe", T0))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void requiresAProvider() {
            assertThatThrownBy(() -> Payment.create(AMOUNT, " ", T0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> Payment.create(AMOUNT, null, T0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Timestamps {

        @Test
        void transitionsUpdateUpdatedAtButNeverCreatedAt() {
            Payment p = paymentIn(CREATED);

            p.authorize("pi_new", T1);

            assertThat(p.createdAt()).isEqualTo(T0);
            assertThat(p.updatedAt()).isEqualTo(T1);
        }
    }

    @Nested
    class Authorization {

        @Test
        void recordsTheProviderReference() {
            Payment p = paymentIn(CREATED);

            p.authorize("pi_123", T1);

            assertThat(p.status()).isEqualTo(AUTHORIZED);
            assertThat(p.providerReference()).isEqualTo("pi_123");
            assertThat(p.provider()).isEqualTo("stripe"); // unchanged: fixed at creation
        }

        @Test
        void requiresAReferenceAndStaysCreatedWithoutOne() {
            Payment p = paymentIn(CREATED);

            assertThatThrownBy(() -> p.authorize(" ", T1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.authorize(null, T1)).isInstanceOf(IllegalArgumentException.class);

            assertThat(p.status()).isEqualTo(CREATED);
            assertThat(p.providerReference()).isNull();
        }

        @Test
        void aRejectedAuthorizeDoesNotOverwriteTheReference() {
            Payment p = paymentIn(AUTHORIZED); // reference "pi_fixture"

            assertThatThrownBy(() -> p.authorize("pi_other", T1))
                    .isInstanceOf(InvalidPaymentStateTransitionException.class);

            assertThat(p.providerReference()).isEqualTo("pi_fixture");
        }
    }

    @Nested
    class Failure {

        @Test
        void recordsTheReason() {
            Payment p = paymentIn(AUTHORIZED);

            p.fail("card_declined", T1);

            assertThat(p.status()).isEqualTo(FAILED);
            assertThat(p.failureReason()).isEqualTo("card_declined");
        }

        @Test
        void requiresAReason() {
            Payment p = paymentIn(CREATED);

            assertThatThrownBy(() -> p.fail(" ", T1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.fail(null, T1)).isInstanceOf(IllegalArgumentException.class);
            assertThat(p.status()).isEqualTo(CREATED);
        }

        @Test
        void truncatesOverlongReasonsToTheColumnSize() {
            Payment p = paymentIn(CREATED);

            p.fail("x".repeat(1000), T1);

            assertThat(p.failureReason()).hasSize(Payment.MAX_FAILURE_REASON_LENGTH);
        }

        @Test
        void aRejectedFailDoesNotRecordTheReason() {
            Payment p = paymentIn(CAPTURED);

            assertThatThrownBy(() -> p.fail("too_late", T1)).isInstanceOf(InvalidPaymentStateTransitionException.class);

            assertThat(p.failureReason()).isNull();
        }
    }

    @Nested
    class Refunds {

        @Test
        void partialRefundTracksTheTotal() {
            Payment p = paymentIn(CAPTURED);

            p.refund(Money.of(300, "USD"), T1);

            assertThat(p.status()).isEqualTo(PARTIALLY_REFUNDED);
            assertThat(p.refundedAmount()).isEqualTo(Money.of(300, "USD"));
        }

        @Test
        void severalPartialRefundsAccumulateAndTheLastOneCompletesTheRefund() {
            Payment p = paymentIn(CAPTURED);

            p.refund(Money.of(300, "USD"), T1);
            p.refund(Money.of(300, "USD"), T1);
            assertThat(p.status()).isEqualTo(PARTIALLY_REFUNDED);
            assertThat(p.refundedAmount()).isEqualTo(Money.of(600, "USD"));

            p.refund(Money.of(400, "USD"), T1);
            assertThat(p.status()).isEqualTo(REFUNDED);
            assertThat(p.refundedAmount()).isEqualTo(AMOUNT);
        }

        @Test
        void fullRefundInOneGoIsRefunded() {
            Payment p = paymentIn(CAPTURED);

            p.refund(AMOUNT, T1);

            assertThat(p.status()).isEqualTo(REFUNDED);
        }

        @Test
        void refundingMoreThanRemainsIsRejectedAndChangesNothing() {
            Payment p = paymentIn(PARTIALLY_REFUNDED); // 300 of 1000 refunded, 700 left

            assertThatThrownBy(() -> p.refund(Money.of(701, "USD"), T1))
                    .isInstanceOf(InvalidRefundException.class)
                    .hasMessageContaining("700 USD");

            assertThat(p.status()).isEqualTo(PARTIALLY_REFUNDED);
            assertThat(p.refundedAmount()).isEqualTo(PARTIAL_REFUND);
            assertThat(p.updatedAt()).isEqualTo(T0);
        }

        @Test
        void refundingExactlyWhatRemainsIsAllowed() {
            Payment p = paymentIn(PARTIALLY_REFUNDED);

            p.refund(Money.of(700, "USD"), T1);

            assertThat(p.status()).isEqualTo(REFUNDED);
        }

        @Test
        void zeroRefundIsRejected() {
            Payment p = paymentIn(CAPTURED);

            assertThatThrownBy(() -> p.refund(Money.of(0, "USD"), T1)).isInstanceOf(InvalidRefundException.class);

            assertThat(p.status()).isEqualTo(CAPTURED);
        }

        @Test
        void refundInAnotherCurrencyIsRejected() {
            Payment p = paymentIn(CAPTURED);

            assertThatThrownBy(() -> p.refund(Money.of(100, "EUR"), T1)).isInstanceOf(CurrencyMismatchException.class);

            assertThat(p.status()).isEqualTo(CAPTURED);
            assertThat(p.refundedAmount().isZero()).isTrue();
        }

        @Test
        void refundingAPaymentThatWasNeverCapturedIsAStateErrorNotAnAmountError() {
            Payment p = paymentIn(AUTHORIZED);

            // 5000 also exceeds the payment amount, but the status problem is reported first.
            assertThatThrownBy(() -> p.refund(Money.of(5000, "USD"), T1))
                    .isInstanceOf(InvalidPaymentStateTransitionException.class);
        }
    }
}
