package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every state change of the aggregate announces itself: that is what the outbox relies on. */
class PaymentEventsTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");

    private static Payment created() {
        return Payment.create(Money.of(1000, "EUR"), "fake-bank", NOW);
    }

    private static List<String> types(Payment p) {
        return p.pullEvents().stream().map(PaymentEvent::type).toList();
    }

    @Test
    void creatingRaisesCreated() {
        Payment p = created();
        assertThat(types(p)).containsExactly("payment.created");
    }

    @Test
    void eachTransitionRaisesExactlyOneEventInOrder() {
        Payment p = created();
        p.authorize("fb_1", NOW);
        p.capture(NOW);
        p.refund(Money.of(400, "EUR"), NOW);
        p.refund(Money.of(600, "EUR"), NOW);
        assertThat(types(p)).containsExactly(
                "payment.created", "payment.authorized", "payment.captured", "payment.refunded", "payment.refunded");
    }

    @Test
    void failingAndCancelingRaiseTheirOwnEvents() {
        Payment failed = created();
        failed.fail("card_declined", NOW);
        Payment canceled = created();
        canceled.cancel(NOW);
        assertThat(types(failed)).containsExactly("payment.created", "payment.failed");
        assertThat(types(canceled)).containsExactly("payment.created", "payment.canceled");
    }

    @Test
    void theEventDescribesTheStateAfterTheChange() {
        Payment p = created();
        p.authorize("fb_1", NOW);
        p.capture(NOW);
        p.pullEvents();
        p.refund(Money.of(400, "EUR"), NOW);

        PaymentEvent event = p.pullEvents().get(0);
        assertThat(event.status()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(event.amountMinor()).isEqualTo(1000);
        assertThat(event.refundedMinor()).isEqualTo(400);
        assertThat(event.currency()).isEqualTo("EUR");
        assertThat(event.provider()).isEqualTo("fake-bank");
        assertThat(event.paymentId()).isEqualTo(p.id());
    }

    @Test
    void aFailureEventCarriesItsReason() {
        Payment p = created();
        p.pullEvents();
        p.fail("card_declined", NOW);
        assertThat(p.pullEvents().get(0).reason()).isEqualTo("card_declined");
    }

    @Test
    void pullingDrainsSoNothingIsRecordedTwice() {
        Payment p = created();
        assertThat(p.pullEvents()).hasSize(1);
        assertThat(p.pullEvents()).isEmpty();
    }

    @Test
    void anIllegalTransitionRaisesNothing() {
        Payment p = created();
        p.pullEvents();
        try {
            p.capture(NOW); // CREATED -> CAPTURED is not allowed
        } catch (InvalidPaymentStateTransitionException expected) {
            // fine
        }
        assertThat(p.pullEvents()).isEmpty();
    }

    @Test
    void reservingAnOperationRaisesNothingBecauseNothingHasHappenedYet() {
        Payment p = created();
        p.authorize("fb_1", NOW);
        p.pullEvents();
        p.beginCapture();
        assertThat(p.pullEvents()).isEmpty();
    }

    @Test
    void failingFreesAPendingOperation() {
        Payment p = created();
        p.authorize("fb_1", NOW);
        p.beginCapture();
        p.fail("provider_reported_failure", NOW);
        assertThat(p.pendingOperation()).isNull();
    }
}
