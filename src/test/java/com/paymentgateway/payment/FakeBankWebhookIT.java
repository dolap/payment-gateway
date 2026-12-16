package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.paymentgateway.idempotency.IdempotentResponse;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.testsupport.PostgresContainerSupport;
import com.paymentgateway.webhook.WebhookService;
import com.paymentgateway.webhook.WebhookSignature;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * FakeBank webhooks over real HTTP and PostgreSQL: signature, deduplication, out-of-order delivery and the
 * interplay with the payment's own capture flow. The webhook replayer runs only when a test calls it.
 */
class FakeBankWebhookIT extends AbstractApiIT {

    @Autowired
    WebhookService webhooks;

    @Autowired
    PaymentService paymentService;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    Clock clock;

    // ---------- helpers ----------

    /** An authorized FakeBank payment (EUR is routed there) and its provider reference. */
    private record Authorized(String id, String reference) {}

    private Authorized authorizedPayment() throws Exception {
        ResponseEntity<String> r = post("/payments", newKey(), createBody(1000, "EUR"));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        String id = json(r).get("id").asText();
        String reference = jdbc.queryForObject(
                "SELECT provider_reference FROM payments WHERE id = ?::uuid", String.class, id);
        assertThat(reference).startsWith("fb_");
        return new Authorized(id, reference);
    }

    private String eventJson(String eventId, String type, String reference, String failureCode, Instant created) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"" + type + "\",\"created\":\"" + created
                + "\",\"data\":{\"paymentReference\":\"" + reference + "\""
                + (failureCode == null ? "" : ",\"failureCode\":\"" + failureCode + "\"") + "}}";
    }

    private String captured(String eventId, String reference) {
        return eventJson(eventId, "payment.captured", reference, null, clock.instant());
    }

    private ResponseEntity<String> deliver(String body) {
        return deliver(body, WebhookSignature.header(PostgresContainerSupport.WEBHOOK_SECRET, clock.instant(),
                body.getBytes(StandardCharsets.UTF_8)));
    }

    private ResponseEntity<String> deliver(String body, String signatureHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (signatureHeader != null) {
            headers.set(WebhookSignature.HEADER, signatureHeader);
        }
        return rest.exchange("/webhooks/fake-bank", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private String outcome(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return json(response).get("outcome").asText();
    }

    private String paymentStatus(String id) {
        return (String) row(id).get("status");
    }

    private List<String> outboxTypes(String paymentId) {
        return jdbc.queryForList(
                "SELECT event_type FROM outbox_events WHERE aggregate_id = ?::uuid ORDER BY seq", String.class, paymentId);
    }

    private String webhookStatus(String eventId) {
        return jdbc.queryForObject("SELECT status FROM webhook_events WHERE event_id = ?", String.class, eventId);
    }

    private String webhookDetail(String eventId) {
        return jdbc.queryForObject("SELECT detail FROM webhook_events WHERE event_id = ?", String.class, eventId);
    }

    // ---------- invalid signature ----------

    private void assertRejectedAndNothingChanged(ResponseEntity<String> response, Authorized p) throws Exception {
        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(json(response).get("code").asText()).isEqualTo("invalid_webhook_signature");
        assertThat(paymentStatus(p.id())).isEqualTo("AUTHORIZED");
        assertThat(count("webhook_events")).isZero();
        assertThat(outboxTypes(p.id())).doesNotContain("payment.captured");
    }

    @Test
    void aWebhookWithNoSignatureIsRejected() throws Exception {
        Authorized p = authorizedPayment();
        assertRejectedAndNothingChanged(deliver(captured("evt_1", p.reference()), null), p);
    }

    @Test
    void aWebhookSignedWithTheWrongSecretIsRejected() throws Exception {
        Authorized p = authorizedPayment();
        String body = captured("evt_1", p.reference());
        String forged = WebhookSignature.header("not-the-secret", clock.instant(), body.getBytes(StandardCharsets.UTF_8));
        assertRejectedAndNothingChanged(deliver(body, forged), p);
    }

    @Test
    void aBodyAlteredAfterSigningIsRejected() throws Exception {
        Authorized p = authorizedPayment();
        String signed = captured("evt_1", p.reference());
        String header = WebhookSignature.header(
                PostgresContainerSupport.WEBHOOK_SECRET, clock.instant(), signed.getBytes(StandardCharsets.UTF_8));
        String altered = signed.replace("evt_1", "evt_2");
        assertRejectedAndNothingChanged(deliver(altered, header), p);
    }

    @Test
    void aGenuineButOldWebhookReplayedLaterIsRejected() throws Exception {
        Authorized p = authorizedPayment();
        String body = captured("evt_1", p.reference());
        String old = WebhookSignature.header(PostgresContainerSupport.WEBHOOK_SECRET,
                clock.instant().minus(Duration.ofMinutes(10)), body.getBytes(StandardCharsets.UTF_8));
        assertRejectedAndNothingChanged(deliver(body, old), p);
    }

    @Test
    void anInvalidSignatureIsNeverMistakenForADuplicate() throws Exception {
        Authorized p = authorizedPayment();
        String body = captured("evt_1", p.reference());
        assertThat(outcome(deliver(body))).isEqualTo("APPLIED");

        // Same event id, forged signature: 401, not "DUPLICATE" (which would confirm the id exists).
        ResponseEntity<String> forged = deliver(body, "t=" + clock.instant().getEpochSecond() + ",v1=" + "0".repeat(64));
        assertThat(forged.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void aSignedButUnreadableBodyIsABadRequestAndStoresNothing() throws Exception {
        assertThat(deliver("not json").getStatusCode().value()).isEqualTo(400);
        assertThat(deliver("{\"type\":\"payment.captured\"}").getStatusCode().value()).isEqualTo(400); // no id
        assertThat(deliver("{\"id\":\"e\",\"type\":\"payment.captured\",\"created\":\"yesterday\","
                        + "\"data\":{\"paymentReference\":\"fb_1\"}}").getStatusCode().value())
                .isEqualTo(400);
        assertThat(count("webhook_events")).isZero();
    }

    // ---------- applying events ----------

    @Test
    void aCaptureEventCapturesTheAuthorizedPaymentAndAnnouncesIt() throws Exception {
        Authorized p = authorizedPayment();

        assertThat(outcome(deliver(captured("evt_1", p.reference())))).isEqualTo("APPLIED");

        assertThat(paymentStatus(p.id())).isEqualTo("CAPTURED");
        assertThat(webhookStatus("evt_1")).isEqualTo("APPLIED");
        assertThat(outboxTypes(p.id())).containsExactly("payment.created", "payment.authorized", "payment.captured");
    }

    @Test
    void aFailureEventFailsTheAuthorizedPaymentWithTheProvidersCode() throws Exception {
        Authorized p = authorizedPayment();

        String body = eventJson("evt_f", "payment.failed", p.reference(), "fraud_suspected", clock.instant());
        assertThat(outcome(deliver(body))).isEqualTo("APPLIED");

        assertThat(paymentStatus(p.id())).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM payments WHERE id = ?::uuid", String.class, p.id()))
                .isEqualTo("fraud_suspected");
        assertThat(outboxTypes(p.id())).endsWith("payment.failed");
    }

    @Test
    void anEventTypeWeDoNotHandleIsAcknowledgedAndIgnored() throws Exception {
        Authorized p = authorizedPayment();
        String body = eventJson("evt_x", "payment.dispute_opened", p.reference(), null, clock.instant());

        assertThat(outcome(deliver(body))).isEqualTo("IGNORED"); // 200: a 4xx would make the provider resend forever
        assertThat(webhookDetail("evt_x")).isEqualTo("unsupported_event_type");
        assertThat(paymentStatus(p.id())).isEqualTo("AUTHORIZED");
    }

    // ---------- duplicates ----------

    @Test
    void aRedeliveredEventIsAcknowledgedButNotAppliedTwice() throws Exception {
        Authorized p = authorizedPayment();
        String body = captured("evt_1", p.reference());

        assertThat(outcome(deliver(body))).isEqualTo("APPLIED");
        assertThat(outcome(deliver(body))).isEqualTo("DUPLICATE");
        assertThat(outcome(deliver(body))).isEqualTo("DUPLICATE");

        assertThat(count("webhook_events")).isEqualTo(1);
        assertThat(outboxTypes(p.id()).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    @Test
    void aDuplicateIsRecognisedEvenWhenItsFirstDeliveryWasIgnored() throws Exception {
        Authorized p = authorizedPayment();
        deliver(captured("evt_1", p.reference())); // applied
        String stale = eventJson("evt_2", "payment.failed", p.reference(), "late", clock.instant());

        assertThat(outcome(deliver(stale))).isEqualTo("IGNORED");
        assertThat(outcome(deliver(stale))).isEqualTo("DUPLICATE");
    }

    @Test
    void sameEventIdFromConcurrentDeliveriesIsAppliedExactlyOnce() throws Exception {
        Authorized p = authorizedPayment();
        String body = captured("evt_race", p.reference());

        List<ResponseEntity<String>> responses = concurrently(CONCURRENCY, i -> deliver(body));

        List<String> outcomes = responses.stream().map(r -> {
            try {
                return outcome(r);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }).toList();
        assertThat(outcomes.stream().filter("APPLIED"::equals)).hasSize(1);
        assertThat(outcomes.stream().filter("DUPLICATE"::equals)).hasSize(CONCURRENCY - 1);
        assertThat(count("webhook_events")).isEqualTo(1);
        assertThat(paymentStatus(p.id())).isEqualTo("CAPTURED");
        assertThat(outboxTypes(p.id()).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    // ---------- out of order ----------

    @Test
    void anEventForAPaymentWeDoNotKnowYetIsKeptAndAppliedOnceThePaymentExists() throws Exception {
        // FakeBank's webhook beat our own create: the provider reference is not stored yet.
        assertThat(outcome(deliver(captured("evt_early", "fb_not_stored_yet")))).isEqualTo("PARKED");
        assertThat(webhookStatus("evt_early")).isEqualTo("PARKED");
        assertThat(webhookDetail("evt_early")).isEqualTo("payment_not_found");
        assertThat(webhooks.replayParked()).isZero(); // still nothing to apply it to
        assertThat(webhookStatus("evt_early")).isEqualTo("PARKED");

        // Our create finishes: the payment now has that reference.
        Authorized p = authorizedPayment();
        jdbc.update("UPDATE payments SET provider_reference = 'fb_not_stored_yet' WHERE id = ?::uuid", p.id());

        assertThat(webhooks.replayParked()).isEqualTo(1);

        assertThat(paymentStatus(p.id())).isEqualTo("CAPTURED");
        assertThat(webhookStatus("evt_early")).isEqualTo("APPLIED");
        assertThat(outboxTypes(p.id())).endsWith("payment.captured");
        assertThat(webhooks.replayParked()).isZero(); // nothing left, and nothing applied twice
    }

    @Test
    void parkedEventsAreReplayedByProviderTimeEvenWhenDeliveredNewestFirst() throws Exception {
        replayParkedPair(true);
    }

    /** The other delivery order: without it, "sorted by arrival" (either direction) could pass for "sorted by provider time". */
    @Test
    void parkedEventsAreReplayedByProviderTimeEvenWhenDeliveredOldestFirst() throws Exception {
        replayParkedPair(false);
    }

    private void replayParkedPair(boolean newestFirst) throws Exception {
        Instant t1 = clock.instant().minusSeconds(60);
        Instant t2 = clock.instant().minusSeconds(30);
        String earlierFailure = eventJson("evt_earlier", "payment.failed", "fb_ordered", "declined_by_issuer", t1);
        String laterCapture = eventJson("evt_later", "payment.captured", "fb_ordered", null, t2);
        deliver(newestFirst ? laterCapture : earlierFailure);
        deliver(newestFirst ? earlierFailure : laterCapture);
        assertThat(count("webhook_events")).isEqualTo(2);

        Authorized p = authorizedPayment();
        jdbc.update("UPDATE payments SET provider_reference = 'fb_ordered' WHERE id = ?::uuid", p.id());
        webhooks.replayParked();

        // The failure happened first, so the payment failed and the later capture contradicts it.
        assertThat(paymentStatus(p.id())).isEqualTo("FAILED");
        assertThat(webhookStatus("evt_earlier")).isEqualTo("APPLIED");
        assertThat(webhookStatus("evt_later")).isEqualTo("IGNORED");
        assertThat(webhookDetail("evt_later")).isEqualTo("payment_is_failed");
    }

    @Test
    void aParkedEventThatNeverBecomesApplicableExpiresAndIsFlagged() throws Exception {
        deliver(captured("evt_orphan", "fb_never_exists"));
        jdbc.update("UPDATE webhook_events SET received_at = now() - interval '2 days'");

        assertThat(webhooks.replayParked()).isEqualTo(1);

        assertThat(webhookStatus("evt_orphan")).isEqualTo("EXPIRED");
        assertThat(webhookDetail("evt_orphan")).isEqualTo("parked_longer_than_ttl");
        assertThat(webhooks.replayParked()).isZero();
    }

    @Test
    void aFailureThatArrivesAfterTheCaptureDoesNotUndoTheCapture() throws Exception {
        Authorized p = authorizedPayment();
        deliver(captured("evt_1", p.reference()));

        String stale = eventJson("evt_2", "payment.failed", p.reference(), "late", clock.instant());
        assertThat(outcome(deliver(stale))).isEqualTo("IGNORED");

        assertThat(paymentStatus(p.id())).isEqualTo("CAPTURED");
        assertThat(webhookDetail("evt_2")).isEqualTo("payment_is_captured");
        assertThat(outboxTypes(p.id())).doesNotContain("payment.failed");
    }

    @Test
    void aCaptureThatArrivesAfterTheFailureDoesNotResurrectThePayment() throws Exception {
        Authorized p = authorizedPayment();
        deliver(eventJson("evt_1", "payment.failed", p.reference(), "declined", clock.instant()));

        assertThat(outcome(deliver(captured("evt_2", p.reference())))).isEqualTo("IGNORED");

        assertThat(paymentStatus(p.id())).isEqualTo("FAILED");
        assertThat(outboxTypes(p.id())).doesNotContain("payment.captured");
    }

    @Test
    void aCaptureEventForAPaymentWeAlreadyCapturedOurselvesChangesNothing() throws Exception {
        Authorized p = authorizedPayment();
        assertThat(post("/payments/" + p.id() + "/capture", newKey(), null).getStatusCode().value()).isEqualTo(200);

        assertThat(outcome(deliver(captured("evt_1", p.reference())))).isEqualTo("IGNORED");

        assertThat(webhookDetail("evt_1")).isEqualTo("already_captured");
        assertThat(outboxTypes(p.id()).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    @Test
    void aCaptureEventAlsoSettlesOurOwnCaptureRequestThatWasStillWaitingOnTheProvider() throws Exception {
        Authorized p = authorizedPayment();
        UUID id = UUID.fromString(p.id());
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        var operation = paymentService.captureOperation(id);
        tx.execute(s -> operation.prepare()); // capture reserved; the provider call is "in flight"
        assertThat(row(p.id()).get("pending_operation")).isEqualTo("CAPTURE");

        assertThat(outcome(deliver(captured("evt_1", p.reference())))).isEqualTo("APPLIED"); // webhook wins the race
        assertThat(row(p.id()).get("pending_operation")).isNull();

        ProviderResult result = operation.callExternal(id, "client-key");
        IdempotentResponse<PaymentResponse> response = tx.execute(s -> operation.complete(id, result));

        assertThat(response.status()).isEqualTo(200); // not an invalid-transition error
        assertThat(paymentStatus(p.id())).isEqualTo("CAPTURED");
        assertThat(outboxTypes(p.id()).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    @Test
    void aFailureEventFreesTheReservationOfACaptureThatCanNeverSucceed() throws Exception {
        Authorized p = authorizedPayment();
        new TransactionTemplate(transactionManager).execute(s -> paymentService.captureOperation(UUID.fromString(p.id())).prepare());

        deliver(eventJson("evt_1", "payment.failed", p.reference(), "declined", clock.instant()));

        assertThat(paymentStatus(p.id())).isEqualTo("FAILED");
        assertThat(row(p.id()).get("pending_operation")).isNull();
    }

    @Test
    void webhookLogsAndResponsesNeverEchoTheSecret() throws Exception {
        ResponseEntity<String> rejected = deliver("{}", "t=1,v1=00");
        assertThat(rejected.getBody()).doesNotContain(PostgresContainerSupport.WEBHOOK_SECRET);
        JsonNode problem = json(rejected);
        assertThat(problem.get("detail").asText()).doesNotContainIgnoringCase("mismatch").doesNotContainIgnoringCase("timestamp");
    }
}
