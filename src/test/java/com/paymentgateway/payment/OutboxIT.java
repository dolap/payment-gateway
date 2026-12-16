package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.paymentgateway.outbox.Outbox;
import com.paymentgateway.outbox.OutboxEvent;
import com.paymentgateway.outbox.OutboxRelay;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Transactional outbox against real PostgreSQL: events commit with the state change or not at all, and the
 * relay publishes them in order, at least once, from one instance at a time. The relay runs only when a
 * test calls it.
 */
class OutboxIT extends AbstractApiIT {

    @Autowired
    OutboxRelay relay;

    @Autowired
    Outbox outbox;

    @Autowired
    PaymentRepository payments;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    Clock clock;

    private String eurPayment() throws Exception {
        ResponseEntity<String> r = post("/payments", newKey(), createBody(1000, "EUR"));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        return json(r).get("id").asText();
    }

    private List<String> eventTypes(String paymentId) {
        return jdbc.queryForList(
                "SELECT event_type FROM outbox_events WHERE aggregate_id = ?::uuid ORDER BY seq", String.class, paymentId);
    }

    private int unpublished() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Integer.class);
    }

    // ---------- writing: no dual write ----------

    @Test
    void everyStateChangeWritesExactlyOneEventInTheSameTransaction() throws Exception {
        String id = eurPayment();
        assertThat(post("/payments/" + id + "/capture", newKey(), null).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/payments/" + id + "/refund", newKey(), money(400, "EUR")).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/payments/" + id + "/refund", newKey(), money(600, "EUR")).getStatusCode().value()).isEqualTo(200);

        assertThat(eventTypes(id)).containsExactly(
                "payment.created", "payment.authorized", "payment.captured", "payment.refunded", "payment.refunded");
    }

    @Test
    void stripePaymentsAnnounceThemselvesToo() throws Exception {
        String id = createCapturedPayment(2500); // USD goes to the (fake) Stripe

        assertThat(eventTypes(id)).containsExactly("payment.created", "payment.authorized", "payment.captured");
    }

    @Test
    void aDeclinedCreateAnnouncesTheFailure() throws Exception {
        STRIPE.declineWith("insufficient_funds");
        ResponseEntity<String> r = post("/payments", newKey(), createBody(1000, "USD"));
        String id = json(r).get("id").asText();

        assertThat(json(r).get("status").asText()).isEqualTo("FAILED");
        assertThat(eventTypes(id)).containsExactly("payment.created", "payment.failed");
    }

    @Test
    void anEventIsNeverWrittenWhenTheStateChangeRollsBack() throws Exception {
        String id = eurPayment();
        int before = count("outbox_events");
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    com.paymentgateway.payment.Payment p = payments.findForUpdate(UUID.fromString(id)).orElseThrow();
                    p.capture(clock.instant());
                    outbox.record(p); // inserted ...
                    throw new IllegalStateException("crash before commit"); // ... and rolled back with the capture
                }))
                .hasMessage("crash before commit");

        assertThat(row(id).get("status")).isEqualTo("AUTHORIZED");
        assertThat(count("outbox_events")).isEqualTo(before);
    }

    @Test
    void recordingOutsideATransactionFailsInsteadOfWritingAnEventOnItsOwn() {
        com.paymentgateway.payment.Payment p =
                com.paymentgateway.payment.Payment.create(Money.of(100, "EUR"), "fake-bank", clock.instant());

        assertThatThrownBy(() -> outbox.record(p)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void aRefusedOperationAnnouncesNothing() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        int before = eventTypes(id).size();

        assertThat(post("/payments/" + id + "/capture", newKey(), null).getStatusCode().value()).isEqualTo(409);
        assertThat(post("/payments/" + id + "/refund", newKey(), money(5000, "EUR")).getStatusCode().value()).isEqualTo(422);

        assertThat(eventTypes(id)).hasSize(before);
    }

    @Test
    void anIdempotentReplayDoesNotAnnounceTwice() throws Exception {
        String id = eurPayment();
        String key = newKey();
        post("/payments/" + id + "/capture", key, null);
        ResponseEntity<String> replay = post("/payments/" + id + "/capture", key, null);

        assertThat(replay.getHeaders().getFirst(REPLAYED)).isEqualTo("true");
        assertThat(eventTypes(id).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    @Test
    void concurrentCapturesProduceOneCaptureEvent() throws Exception {
        String id = eurPayment();

        List<ResponseEntity<String>> responses = concurrently(CONCURRENCY, i -> post("/payments/" + id + "/capture", newKey(), null));

        assertThat(countWithStatus(responses, 200)).isEqualTo(1);
        assertThat(eventTypes(id).stream().filter("payment.captured"::equals)).hasSize(1);
    }

    @Test
    void theEventCarriesTheStateAndNoSecrets() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        post("/payments/" + id + "/refund", newKey(), money(300, "EUR"));

        String payload = jdbc.queryForObject(
                "SELECT payload FROM outbox_events WHERE aggregate_id = ?::uuid AND event_type = 'payment.refunded'",
                String.class, id);
        JsonNode event = mapper.readTree(payload);

        assertThat(event.get("paymentId").asText()).isEqualTo(id);
        assertThat(event.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(event.get("amountMinor").asLong()).isEqualTo(1000);
        assertThat(event.get("refundedMinor").asLong()).isEqualTo(300);
        assertThat(event.get("currency").asText()).isEqualTo("EUR");
        assertThat(event.get("provider").asText()).isEqualTo("fake-bank");
        assertThat(payload).doesNotContain("pm_card_visa"); // the payment method token never leaves
    }

    // ---------- publishing ----------

    @Test
    void theRelayPublishesInOrderAndMarksEventsPublished() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        post("/payments/" + id + "/refund", newKey(), money(400, "EUR"));
        assertThat(unpublished()).isEqualTo(4);

        assertThat(relay.publishPending()).isEqualTo(4);

        assertThat(PUBLISHER.publishedTypes())
                .containsExactly("payment.created", "payment.authorized", "payment.captured", "payment.refunded");
        assertThat(unpublished()).isZero();
        assertThat(relay.publishPending()).isZero(); // nothing is published twice
        assertThat(PUBLISHER.published()).hasSize(4);
    }

    @Test
    void aFailingBrokerStopsTheBatchSoOrderIsKeptAndNothingIsLost() throws Exception {
        String id = eurPayment();
        post("/payments/" + id + "/capture", newKey(), null);
        PUBLISHER.failWhen(e -> e.type().equals("payment.authorized"));

        assertThat(relay.publishPending()).isEqualTo(1); // created went out, authorized failed

        assertThat(PUBLISHER.publishedTypes()).containsExactly("payment.created");
        assertThat(unpublished()).isEqualTo(2); // authorized and captured: captured must not overtake it
        var failed = jdbc.queryForMap("SELECT attempts, last_error FROM outbox_events WHERE event_type = 'payment.authorized'");
        assertThat(failed.get("attempts")).isEqualTo(1);
        assertThat((String) failed.get("last_error")).contains("broker unavailable");

        PUBLISHER.failWhen(e -> false); // the broker recovers
        assertThat(relay.publishPending()).isEqualTo(2);

        assertThat(PUBLISHER.publishedTypes()).containsExactly("payment.created", "payment.authorized", "payment.captured");
        assertThat(unpublished()).isZero();
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE event_type = 'payment.authorized'", String.class))
                .isNull();
    }

    @Test
    void aCrashBetweenPublishingAndMarkingRepublishesSoConsumersMustDeduplicateOnTheEventId() throws Exception {
        eurPayment();
        PUBLISHER.crashAfterPublishing(e -> e.type().equals("payment.authorized"));

        relay.publishPending(); // the broker got "authorized", but we never got to mark it
        PUBLISHER.crashAfterPublishing(e -> false);
        relay.publishPending();

        List<UUID> ids = PUBLISHER.published().stream().map(OutboxEvent::id).toList();
        assertThat(ids).hasSize(3); // created, authorized, authorized again
        assertThat(new HashSet<>(ids)).hasSize(2); // ... with the same id both times
        assertThat(unpublished()).isZero();
    }

    @Test
    void onlyOneRelayPublishesAtATimeSoNothingIsPublishedTwice() throws Exception {
        for (int i = 0; i < 3; i++) {
            eurPayment();
        }
        assertThat(unpublished()).isEqualTo(6);
        PUBLISHER.delayEach(Duration.ofMillis(100)); // holds the relay long enough for the other to try

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var go = new CountDownLatch(1);
            List<Future<Integer>> runs = List.of(
                    pool.submit(() -> { go.await(); return relay.publishPending(); }),
                    pool.submit(() -> { go.await(); return relay.publishPending(); }));
            go.countDown();
            int total = 0;
            for (var run : runs) {
                total += run.get(30, TimeUnit.SECONDS);
            }

            assertThat(total).isEqualTo(6);
        } finally {
            pool.shutdownNow();
        }
        List<UUID> ids = PUBLISHER.published().stream().map(OutboxEvent::id).toList();
        assertThat(ids).hasSize(6).doesNotHaveDuplicates();
    }

    @Test
    void eventsOfOnePaymentArePublishedInTheOrderTheyHappenedEvenWithManyPayments() throws Exception {
        String a = eurPayment();
        String b = eurPayment();
        post("/payments/" + b + "/capture", newKey(), null);
        post("/payments/" + a + "/capture", newKey(), null);

        relay.publishPending();

        for (String id : List.of(a, b)) {
            List<String> seen = PUBLISHER.published().stream()
                    .filter(e -> e.aggregateId().toString().equals(id))
                    .map(OutboxEvent::type)
                    .toList();
            assertThat(seen).containsExactly("payment.created", "payment.authorized", "payment.captured");
        }
    }
}
