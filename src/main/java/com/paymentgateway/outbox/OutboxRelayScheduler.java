package com.paymentgateway.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drives the relay on a timer. Switch off with {@code gateway.outbox.relay.enabled=false} (tests do, to call the relay themselves). */
@Component
@ConditionalOnProperty(name = "gateway.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelay relay;

    OutboxRelayScheduler(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${gateway.outbox.relay.poll-interval:1s}")
    void run() {
        try {
            relay.publishPending();
        } catch (RuntimeException e) {
            log.error("Outbox relay run failed", e); // the next tick retries
        }
    }
}
