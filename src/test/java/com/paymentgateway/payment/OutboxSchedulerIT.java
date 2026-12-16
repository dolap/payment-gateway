package com.paymentgateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.testsupport.PostgresContainerSupport;
import com.paymentgateway.webhook.WebhookSignature;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

/** The timers themselves: with the background loops on, nobody calls the relay or the replayer by hand. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "gateway.idempotency.lease-duration=3s",
            "gateway.providers.stripe.read-timeout=1s",
            "gateway.providers.fake-bank.min-latency=0ms",
            "gateway.providers.fake-bank.max-latency=0ms",
            "gateway.providers.fake-bank.failure-rate=0",
            "gateway.resilience.call-timeout=2s",
            "gateway.resilience.retry.max-attempts=1",
            "gateway.resilience.circuit-breaker.sliding-window-size=1000",
            "gateway.resilience.circuit-breaker.minimum-calls=1000",
            "gateway.outbox.relay.enabled=true",
            "gateway.outbox.relay.poll-interval=100ms",
            "gateway.webhooks.replay.enabled=true",
            "gateway.webhooks.replay.interval=100ms"
        })
// Closes its context afterwards: otherwise this relay would keep running against the shared database and
// publish events that other test classes are asserting on.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxSchedulerIT extends AbstractApiIT {

    @Test
    void theRelayPublishesNewEventsByItself() throws Exception {
        String id = createCapturedPayment(1000); // USD, via the fake Stripe

        awaitTrue("all three events published", () -> PUBLISHER.publishedTypes().size() >= 3);

        assertThat(PUBLISHER.publishedTypes()).containsExactly("payment.created", "payment.authorized", "payment.captured");
        awaitTrue("events marked published", () ->
                jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Integer.class) == 0);
        assertThat(id).isNotBlank();
    }

    @Test
    void theReplayerAppliesAParkedWebhookByItselfOnceThePaymentIsKnown() throws Exception {
        String body = "{\"id\":\"evt_timer\",\"type\":\"payment.captured\",\"created\":\"" + Instant.now()
                + "\",\"data\":{\"paymentReference\":\"fb_arrives_later\"}}";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(WebhookSignature.HEADER, WebhookSignature.header(
                PostgresContainerSupport.WEBHOOK_SECRET, Instant.now(), body.getBytes(StandardCharsets.UTF_8)));
        assertThat(rest.exchange("/webhooks/fake-bank", HttpMethod.POST, new HttpEntity<>(body, headers), String.class)
                        .getBody())
                .contains("PARKED");

        String id = json(post("/payments", newKey(), createBody(1000, "EUR"))).get("id").asText();
        jdbc.update("UPDATE payments SET provider_reference = 'fb_arrives_later' WHERE id = ?::uuid", id);

        awaitTrue("payment captured by the replayer", () -> "CAPTURED".equals(row(id).get("status")));
    }
}
