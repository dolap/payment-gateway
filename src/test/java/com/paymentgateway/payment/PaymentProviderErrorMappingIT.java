package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * How what the provider says maps onto the payment state machine, and what the provider is sent:
 * double capture, refund before capture, "already captured", "already refunded", and per-operation keys.
 */
class PaymentProviderErrorMappingIT extends AbstractApiIT {

    private List<String> stripeKeysAfter(int skip) {
        return STRIPE.requestKeys().subList(skip, STRIPE.requestCount());
    }

    @Test
    void everyOperationGetsItsOwnProviderKeyDerivedFromTheClientsKey() throws Exception {
        String createKey = newKey();
        String captureKey = newKey();
        String refundKey = newKey();
        String id = json(post("/payments", createKey, createBody(1000, "USD"))).get("id").asText();

        post("/payments/" + id + "/capture", captureKey, null);
        post("/payments/" + id + "/refund", refundKey, money(300, "USD"));

        assertThat(STRIPE.requestKeys())
                .containsExactly(createKey, "capture:" + captureKey, "refund:" + refundKey);
    }

    @Test
    void aSecondCaptureWithAnotherKeyIsAnInvalidTransitionAndNeverReachesStripe() throws Exception {
        String id = createCapturedPayment(1000);
        int requests = STRIPE.requestCount();

        ResponseEntity<String> second = post("/payments/" + id + "/capture", newKey(), null);

        assertThat(second.getStatusCode().value()).isEqualTo(409);
        assertThat(json(second).get("code").asText()).isEqualTo("invalid_state_transition");
        assertThat(STRIPE.requestCount()).as("Stripe was not asked").isEqualTo(requests);
        assertThat(STRIPE.capturesApplied()).isEqualTo(1);
        assertThat(row(id)).containsEntry("status", "CAPTURED").containsEntry("pending_operation", null);
    }

    @Test
    void refundingBeforeCaptureIsRefusedWithoutReachingStripe() throws Exception {
        String id = createPayment(1000); // AUTHORIZED only
        int requests = STRIPE.requestCount();

        ResponseEntity<String> r = post("/payments/" + id + "/refund", newKey(), money(100, "USD"));

        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(json(r).get("code").asText()).isEqualTo("invalid_state_transition");
        assertThat(STRIPE.requestCount()).isEqualTo(requests);
        assertThat(STRIPE.refundsCreated()).isZero();
        assertThat(row(id)).containsEntry("status", "AUTHORIZED").containsEntry("pending_operation", null);
        assertThat(count("idempotency_keys")).as("only the create consumed a key").isEqualTo(1);
    }

    @Test
    void ifStripeSaysAlreadyCapturedThePaymentCatchesUpInsteadOfFailing() throws Exception {
        String id = createPayment(1000); // our state: AUTHORIZED. Stripe's: captured out of band.
        STRIPE.failNext(1, 400, "payment_intent_unexpected_state");

        ResponseEntity<String> r = post("/payments/" + id + "/capture", newKey(), null);

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(json(r).get("status").asText()).isEqualTo("CAPTURED");
        assertThat(row(id)).containsEntry("status", "CAPTURED").containsEntry("pending_operation", null);
    }

    @Test
    void ifStripeSaysAlreadyRefundedNothingIsAppliedAndThePaymentIsFreed() throws Exception {
        String id = createCapturedPayment(1000);
        STRIPE.failNext(1, 400, "charge_already_refunded");

        ResponseEntity<String> r = post("/payments/" + id + "/refund", newKey(), money(300, "USD"));

        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(row(id)).as("we cannot know what Stripe refunded, so we do not guess")
                .containsEntry("status", "CAPTURED")
                .containsEntry("refunded_minor", 0L)
                .containsEntry("pending_operation", null);
    }

    @Test
    void aCardDeclineOnRefundIsAlsoRefusedAndFreesThePayment() throws Exception {
        String id = createCapturedPayment(1000);
        STRIPE.failNext(1, 402, "card_declined");

        ResponseEntity<String> r = post("/payments/" + id + "/refund", newKey(), money(300, "USD"));

        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(row(id)).containsEntry("refunded_minor", 0L).containsEntry("pending_operation", null);
        assertThat(post("/payments/" + id + "/refund", newKey(), money(300, "USD")).getStatusCode().value())
                .isEqualTo(200);
    }
}
