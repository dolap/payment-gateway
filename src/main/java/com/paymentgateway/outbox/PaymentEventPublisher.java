package com.paymentgateway.outbox;

/**
 * Where outbox events finally go (a broker, a webhook to the merchant, ...). Delivery is at least once:
 * the same event can be published again after a crash between publishing and marking it published, so
 * the consumer deduplicates on {@link OutboxEvent#id()}.
 */
public interface PaymentEventPublisher {

    /** @throws RuntimeException if the event was not accepted; the relay keeps it and retries later */
    void publish(OutboxEvent event);
}
