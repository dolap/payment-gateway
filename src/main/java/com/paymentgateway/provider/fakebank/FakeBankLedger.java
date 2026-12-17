package com.paymentgateway.provider.fakebank;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * What the simulated bank has actually done, in memory. It exists so there is something to reconcile
 * against: a real provider offers a settlement report or a list API; this is FakeBank's. Lost on restart.
 */
@Component
public class FakeBankLedger {

    public enum Status { AUTHORIZED, CAPTURED, CANCELED }

    public record Entry(String reference, Status status, long amountMinor, String currency, long refundedMinor,
            Instant createdAt, Instant updatedAt) {}

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired
    public FakeBankLedger(Clock clock) {
        this.clock = clock;
    }

    public FakeBankLedger() {
        this(Clock.systemUTC());
    }

    void authorized(String reference, long amountMinor, String currency) {
        Instant now = clock.instant();
        entries.put(reference, new Entry(reference, Status.AUTHORIZED, amountMinor, currency, 0, now, now));
    }

    void captured(String reference) {
        change(reference, e -> new Entry(e.reference, Status.CAPTURED, e.amountMinor, e.currency, e.refundedMinor, e.createdAt, clock.instant()));
    }

    void canceled(String reference) {
        change(reference, e -> new Entry(e.reference, Status.CANCELED, e.amountMinor, e.currency, e.refundedMinor, e.createdAt, clock.instant()));
    }

    void refunded(String reference, long amountMinor) {
        change(reference, e -> new Entry(e.reference, e.status, e.amountMinor, e.currency, e.refundedMinor + amountMinor, e.createdAt, clock.instant()));
    }

    private void change(String reference, java.util.function.UnaryOperator<Entry> f) {
        entries.computeIfPresent(reference, (k, e) -> f.apply(e));
    }

    /** Entries created at or after {@code from}. */
    public List<Entry> since(Instant from) {
        return entries.values().stream().filter(e -> !e.createdAt().isBefore(from)).toList();
    }

    /** Test hooks: make the bank's books disagree with ours. */
    public void put(Entry entry) {
        entries.put(entry.reference(), entry);
    }

    public void remove(String reference) {
        entries.remove(reference);
    }

    public Entry get(String reference) {
        return entries.get(reference);
    }

    public void clear() {
        entries.clear();
    }
}
