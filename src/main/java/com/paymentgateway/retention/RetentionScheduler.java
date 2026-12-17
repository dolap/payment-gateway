package com.paymentgateway.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the cleanup on a timer (default hourly). Switch off with {@code gateway.retention.enabled=false}. */
@Component
@ConditionalOnProperty(name = "gateway.retention.enabled", havingValue = "true", matchIfMissing = true)
class RetentionScheduler {

    private static final Logger log = LoggerFactory.getLogger(RetentionScheduler.class);

    private final RetentionService service;

    RetentionScheduler(RetentionService service) {
        this.service = service;
    }

    @Scheduled(
            fixedDelayString = "${gateway.retention.interval:1h}",
            initialDelayString = "${gateway.retention.initial-delay:5m}")
    void run() {
        try {
            service.cleanUp();
        } catch (RuntimeException e) {
            log.error("Retention cleanup failed", e); // the next tick retries
        }
    }
}
