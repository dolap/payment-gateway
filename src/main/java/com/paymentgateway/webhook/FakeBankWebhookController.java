package com.paymentgateway.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Receives FakeBank's events. Authenticity comes from the HMAC, not from the Idempotency-Key header the
 * merchant API uses: the provider does not send one, and deduplication is by event id instead.
 *
 * <p>The body is taken as raw bytes, because the signature covers exactly what was sent. Nothing is
 * parsed, stored or acted on until the signature has been verified.
 */
@RestController
@RequestMapping("/webhooks")
@EnableConfigurationProperties(WebhookProperties.class)
class FakeBankWebhookController {

    private static final Logger log = LoggerFactory.getLogger(FakeBankWebhookController.class);

    private final WebhookProperties properties;
    private final WebhookService service;
    private final ObjectMapper mapper;
    private final Clock clock;

    FakeBankWebhookController(WebhookProperties properties, WebhookService service, ObjectMapper mapper, Clock clock) {
        this.properties = properties;
        this.service = service;
        this.mapper = mapper;
        this.clock = clock;
    }

    @PostMapping("/fake-bank")
    ResponseEntity<Map<String, String>> receive(
            @RequestHeader(value = WebhookSignature.HEADER, required = false) String signature,
            @RequestBody byte[] body) {
        WebhookSignature.Result verdict = WebhookSignature.verify(
                signature, body, properties.fakeBank().secret(), clock.instant(), properties.fakeBank().tolerance());
        if (verdict != WebhookSignature.Result.VALID) {
            log.warn("Rejected FakeBank webhook: {}", verdict); // never the header or body: they are attacker-controlled
            throw new InvalidWebhookSignatureException(verdict);
        }
        WebhookEvent event = FakeBankWebhookParser.parse(mapper, body);
        WebhookOutcome outcome = service.process(event);
        return ResponseEntity.ok(Map.of("eventId", event.id(), "outcome", outcome.name()));
    }
}
