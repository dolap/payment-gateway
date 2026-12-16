package com.paymentgateway.testsupport;

import com.paymentgateway.outbox.OutboxEvent;
import com.paymentgateway.outbox.PaymentEventPublisher;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/** Test double for the broker: remembers what was published, and can be told to fail or to be slow. */
public final class RecordingPaymentEventPublisher implements PaymentEventPublisher {

    private final List<OutboxEvent> published = new CopyOnWriteArrayList<>();
    private volatile Predicate<OutboxEvent> failWhen = e -> false;
    private volatile Predicate<OutboxEvent> crashAfterPublishing = e -> false;
    private volatile Duration delay = Duration.ZERO;

    @Override
    public void publish(OutboxEvent event) {
        if (!delay.isZero()) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (failWhen.test(event)) {
            throw new IllegalStateException("broker unavailable (simulated)");
        }
        published.add(event);
        if (crashAfterPublishing.test(event)) {
            throw new IllegalStateException("process died after the broker accepted the event (simulated)");
        }
    }

    public List<OutboxEvent> published() {
        return List.copyOf(published);
    }

    public List<String> publishedTypes() {
        return published.stream().map(OutboxEvent::type).toList();
    }

    public void failWhen(Predicate<OutboxEvent> predicate) {
        this.failWhen = predicate;
    }

    /** The broker takes the event, then the caller "dies" before it can mark the event published. */
    public void crashAfterPublishing(Predicate<OutboxEvent> predicate) {
        this.crashAfterPublishing = predicate;
    }

    public void delayEach(Duration delay) {
        this.delay = delay;
    }

    public void reset() {
        published.clear();
        failWhen = e -> false;
        crashAfterPublishing = e -> false;
        delay = Duration.ZERO;
    }
}
