package com.paymentgateway.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs reconciliation on a timer (default hourly, first run after one interval). */
@Component
@ConditionalOnProperty(name = "gateway.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconciliationService service;

    ReconciliationScheduler(ReconciliationService service) {
        this.service = service;
    }

    @Scheduled(
            fixedDelayString = "${gateway.reconciliation.interval:1h}",
            initialDelayString = "${gateway.reconciliation.initial-delay:1h}")
    void run() {
        try {
            service.runAll();
        } catch (RuntimeException e) {
            log.error("Reconciliation run failed", e);
        }
    }
}
