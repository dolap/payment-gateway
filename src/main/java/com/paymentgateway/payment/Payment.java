package com.paymentgateway.payment;

import jakarta.persistence.AttributeOverride;
import jakarta.persistence.AttributeOverrides;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Aggregate root of the payment lifecycle. State only changes through the intent-revealing
 * methods below, each of which funnels through {@link #transitionTo}, so an illegal transition
 * can never slip through silently. There are deliberately no setters.
 *
 * <p>Time is passed in rather than read from a clock, which keeps the entity deterministic to test.
 */
@Entity
@Table(name = "payments")
public class Payment {

    static final int MAX_FAILURE_REASON_LENGTH = 255;

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private PaymentStatus status;

    @Embedded
    @AttributeOverrides({
        @AttributeOverride(name = "minorUnits", column = @Column(name = "amount_minor", nullable = false)),
        @AttributeOverride(name = "currency", column = @Column(name = "currency", nullable = false, length = 3))
    })
    private Money amount;

    /** Total refunded so far, in the same currency as {@link #amount}. */
    @Column(name = "refunded_minor", nullable = false)
    private long refundedMinor;

    @Column(name = "failure_reason", length = MAX_FAILURE_REASON_LENGTH)
    private String failureReason;

    /** Provider chosen by routing when the payment was created; fixed for its lifetime. */
    @Column(length = 32)
    private String provider;

    /** The provider's id for this payment (e.g. Stripe pi_...). Set when the provider authorizes it. */
    @Column(name = "provider_reference", length = 255)
    private String providerReference;

    /**
     * A capture or refund reserved but not yet confirmed by the provider, or null. At most one at a
     * time, so concurrent requests cannot both send money-moving calls for the same payment.
     */
    @Column(name = "pending_operation", length = 16)
    private String pendingOperation;

    /** Optimistic lock: concurrent updates to one payment fail instead of overwriting each other. */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Events raised since the last {@link #pullEvents()}. Never persisted by JPA: the outbox does that. */
    @Transient
    private List<PaymentEvent> events = new ArrayList<>();

    /** For JPA only. */
    protected Payment() {}

    private Payment(UUID id, Money amount, String provider, Instant now) {
        this.id = id;
        this.amount = amount;
        this.provider = provider;
        this.status = PaymentStatus.CREATED;
        this.createdAt = now;
        this.updatedAt = now;
        raise(null, now);
    }

    public static Payment create(Money amount, String provider, Instant now) {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(now, "now");
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("A payment needs a provider");
        }
        if (amount.isZero()) {
            throw new IllegalArgumentException("Payment amount must be positive");
        }
        return new Payment(UUID.randomUUID(), amount, provider, now);
    }

    /** @param providerReference the provider's id for the authorization, needed for later capture/refund */
    public void authorize(String providerReference, Instant now) {
        if (providerReference == null || providerReference.isBlank()) {
            throw new IllegalArgumentException("A provider reference is required to authorize");
        }
        transitionTo(PaymentStatus.AUTHORIZED, now);
        this.providerReference = providerReference;
        raise(null, now);
    }

    public void capture(Instant now) {
        transitionTo(PaymentStatus.CAPTURED, now);
        this.pendingOperation = null;
        raise(null, now);
    }

    /**
     * Reserves the right to send a capture to the provider. Validates now, before anything leaves the
     * system, so a capture that can never be applied is not sent.
     */
    public void beginCapture() {
        requireNoPendingOperation();
        if (!status.canTransitionTo(PaymentStatus.CAPTURED)) {
            throw new InvalidPaymentStateTransitionException(id, status, PaymentStatus.CAPTURED);
        }
        this.pendingOperation = "CAPTURE";
    }

    /** Reserves the right to send this refund to the provider, after the same checks refund() makes. */
    public void beginRefund(Money refund) {
        requireNoPendingOperation();
        checkRefundable(refund);
        this.pendingOperation = "REFUND";
    }

    /** The provider declined the reserved operation: nothing changed at the provider, so free the payment. */
    public void abandonPendingOperation() {
        this.pendingOperation = null;
    }

    private void requireNoPendingOperation() {
        if (pendingOperation != null) {
            throw new PaymentOperationInProgressException(id, pendingOperation);
        }
    }

    public void cancel(Instant now) {
        transitionTo(PaymentStatus.CANCELED, now);
        raise(null, now);
    }

    /**
     * @param reason a short, non-sensitive description (provider decline code, timeout, ...). Never
     *     put card data or tokens here. Longer text is truncated to fit the column.
     */
    public void fail(String reason, Instant now) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A failure reason is required");
        }
        transitionTo(PaymentStatus.FAILED, now);
        this.failureReason = reason.length() > MAX_FAILURE_REASON_LENGTH
                ? reason.substring(0, MAX_FAILURE_REASON_LENGTH)
                : reason;
        this.pendingOperation = null; // FAILED is terminal: nothing can still be awaited
        raise(this.failureReason, now);
    }

    /**
     * Refunds part or all of the captured amount. The resulting status is derived from the totals:
     * REFUNDED once everything is refunded, PARTIALLY_REFUNDED before that.
     */
    public void refund(Money refund, Instant now) {
        Money totalRefunded = checkRefundable(refund);
        transitionTo(totalRefunded.equals(amount) ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED, now);
        this.refundedMinor = totalRefunded.minorUnits();
        this.pendingOperation = null;
        raise(null, now);
    }

    /** @return the total that would be refunded once this refund is applied */
    private Money checkRefundable(Money refund) {
        Objects.requireNonNull(refund, "refund");
        // Status first: refunding a payment that was never captured is a state error, not an amount error.
        if (!status.canTransitionTo(PaymentStatus.PARTIALLY_REFUNDED)) {
            throw new InvalidPaymentStateTransitionException(id, status, PaymentStatus.PARTIALLY_REFUNDED);
        }
        if (refund.isZero()) {
            throw new InvalidRefundException("Refund amount must be positive");
        }
        Money totalRefunded = refundedAmount().add(refund); // throws on currency mismatch
        if (totalRefunded.isGreaterThan(amount)) {
            throw new InvalidRefundException("Refund of " + refund + " exceeds the refundable amount of "
                    + amount.subtract(refundedAmount()) + " on payment " + id);
        }
        return totalRefunded;
    }

    private void transitionTo(PaymentStatus target, Instant now) {
        Objects.requireNonNull(now, "now");
        if (!status.canTransitionTo(target)) {
            throw new InvalidPaymentStateTransitionException(id, status, target);
        }
        this.status = target;
        this.updatedAt = now;
    }

    private void raise(String reason, Instant now) {
        events.add(new PaymentEvent(PaymentEvent.typeFor(status), id, status, amount.minorUnits(),
                amount.currency().getCurrencyCode(), refundedMinor, provider, reason, now));
    }

    /**
     * Returns the events raised since the last call and forgets them. Call it exactly where the change is
     * persisted (see {@code Outbox.record}), so what changed and what is announced cannot diverge.
     */
    public List<PaymentEvent> pullEvents() {
        List<PaymentEvent> pulled = List.copyOf(events);
        events.clear();
        return pulled;
    }

    public UUID id() {
        return id;
    }

    public PaymentStatus status() {
        return status;
    }

    public Money amount() {
        return amount;
    }

    public Money refundedAmount() {
        return new Money(refundedMinor, amount.currency());
    }

    public String failureReason() {
        return failureReason;
    }

    public String provider() {
        return provider;
    }

    public String providerReference() {
        return providerReference;
    }

    /** "CAPTURE" or "REFUND" while one is awaiting the provider, otherwise null. */
    public String pendingOperation() {
        return pendingOperation;
    }

    public Long version() {
        return version;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
