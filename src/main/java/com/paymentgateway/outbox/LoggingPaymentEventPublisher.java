package com.paymentgateway.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Stand-in until a real broker is wired: logs ids and types only, never the payload. */
@Component
class LoggingPaymentEventPublisher implements PaymentEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(LoggingPaymentEventPublisher.class);

    @Override
    public void publish(OutboxEvent event) {
        log.info("Published {} event {} for payment {}", event.type(), event.id(), event.aggregateId());
    }
}
