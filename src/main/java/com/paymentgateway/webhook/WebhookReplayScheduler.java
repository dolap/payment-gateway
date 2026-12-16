package com.paymentgateway.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Retries parked webhook events on a timer. Off with {@code gateway.webhooks.replay.enabled=false}. */
@Component
@ConditionalOnProperty(name = "gateway.webhooks.replay.enabled", havingValue = "true", matchIfMissing = true)
class WebhookReplayScheduler {

    private static final Logger log = LoggerFactory.getLogger(WebhookReplayScheduler.class);

    private final WebhookService service;

    WebhookReplayScheduler(WebhookService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${gateway.webhooks.replay.interval:5s}")
    void run() {
        try {
            service.replayParked();
        } catch (RuntimeException e) {
            log.error("Webhook replay run failed", e);
        }
    }
}
