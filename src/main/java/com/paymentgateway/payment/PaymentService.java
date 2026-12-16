package com.paymentgateway.payment;

import com.paymentgateway.idempotency.IdempotentOperation;
import com.paymentgateway.idempotency.IdempotentResponse;
import com.paymentgateway.outbox.Outbox;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.CaptureRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderRouter;
import com.paymentgateway.provider.RefundRequest;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Application-level payment operations. */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final ProviderRouter router;
    private final Clock clock;
    private final Outbox outbox;

    public PaymentService(PaymentRepository payments, ProviderRouter router, Clock clock, Outbox outbox) {
        this.payments = payments;
        this.router = router;
        this.clock = clock;
        this.outbox = outbox;
    }

    /**
     * Creating a payment talks to a provider, so it runs as the three idempotent phases (see
     * {@code IdempotencyService}). The phase methods below carry no {@code @Transactional}: the
     * transactions are opened around them by the idempotency service, and the provider call in the
     * middle must run with none.
     *
     * <p>A payment is therefore durably visible as CREATED (with its provider chosen) before the
     * provider is called, and moves to AUTHORIZED or FAILED when the provider's answer is stored.
     *
     * @param paymentMethodToken provider-issued token for the customer's payment method; used for the
     *     provider call only and never persisted
     */
    public IdempotentOperation<PaymentResponse, ProviderResult> createOperation(
            Money amount, String paymentMethodToken) {
        return new IdempotentOperation<>() {
            @Override
            public UUID prepare() {
                return prepareCreate(amount);
            }

            @Override
            public ProviderResult callExternal(UUID paymentId, String idempotencyKey) {
                return authorizeAtProvider(paymentId, paymentMethodToken, idempotencyKey);
            }

            @Override
            public IdempotentResponse<PaymentResponse> complete(UUID paymentId, ProviderResult result) {
                return IdempotentResponse.of(201, PaymentResponse.from(completeCreate(paymentId, result)));
            }
        };
    }

    /** Phase 1: pick the provider by the routing rules and persist the payment as CREATED. */
    private UUID prepareCreate(Money amount) {
        PaymentProvider provider = router.select(amount);
        Payment payment = Payment.create(amount, provider.name(), clock.instant());
        payments.save(payment);
        outbox.record(payment); // same transaction as the insert: the event exists iff the payment does
        return payment.id();
    }

    /**
     * Phase 2: no transaction. May run again after a crash or timeout; the idempotency key makes the
     * provider return the original outcome rather than authorize twice.
     */
    private ProviderResult authorizeAtProvider(UUID paymentId, String paymentMethodToken, String idempotencyKey) {
        Payment payment = payments.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
        // The provider recorded on the payment, not the routing rules: those may have changed since.
        PaymentProvider provider = router.byName(payment.provider());
        try {
            return provider.authorize(
                    new AuthorizeRequest(paymentId, payment.amount(), paymentMethodToken, idempotencyKey));
        } catch (ProviderRejectedException e) {
            // The provider refused the request itself: definite, and retrying cannot help. Record the
            // payment as failed rather than leaving it CREATED forever. This is a bug or misconfiguration
            // on our side, so make noise.
            log.error("Provider {} rejected authorization of payment {}: {}", provider.name(), paymentId, e.getMessage());
            return new ProviderResult.Declined("provider_rejected", "The payment provider rejected the request");
        }
        // ProviderUnavailableException is deliberately not caught: the outcome is unknown, so the key must
        // stay open for a retry, which the idempotency service arranges.
    }

    /** Phase 3: apply the provider's answer to the payment. */
    private Payment completeCreate(UUID paymentId, ProviderResult result) {
        Payment payment = payments.findForUpdate(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
        switch (result) {
            case ProviderResult.Succeeded s -> payment.authorize(s.providerReference(), clock.instant());
            case ProviderResult.Declined d -> payment.fail(d.code(), clock.instant());
        }
        outbox.record(payment);
        return payment;
    }

    /**
     * Capture runs the same three phases as create. Phase 1 validates the capture and reserves it on the
     * payment, so a capture that cannot apply is never sent and a concurrent one (different key) is turned
     * away. The client's Idempotency-Key goes to the provider, so a retry after a timeout or crash
     * captures at most once.
     */
    public IdempotentOperation<PaymentResponse, ProviderResult> captureOperation(UUID id) {
        return new IdempotentOperation<>() {
            @Override
            public UUID prepare() {
                lock(id).beginCapture();
                return id;
            }

            @Override
            public ProviderResult callExternal(UUID paymentId, String idempotencyKey) {
                Payment payment = payments.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
                String providerKey = ProviderIdempotencyKeys.forOperation("capture", idempotencyKey);
                return callProvider("capture", payment, provider ->
                        provider.capture(new CaptureRequest(paymentId, payment.providerReference(), providerKey)));
            }

            @Override
            public IdempotentResponse<PaymentResponse> complete(UUID paymentId, ProviderResult result) {
                Payment payment = lock(paymentId);
                return switch (result) {
                    case ProviderResult.Succeeded s -> {
                        captureIfNotYet(payment);
                        yield IdempotentResponse.of(200, PaymentResponse.from(payment));
                    }
                    // The provider says it is already captured, which is what this request wanted. Our
                    // state was behind, so catch up rather than report a failure.
                    case ProviderResult.Declined d when ProviderResult.Declined.ALREADY_CAPTURED.equals(d.code()) -> {
                        log.warn("Provider {} reports payment {} already captured; marking it captured", payment.provider(), payment.id());
                        captureIfNotYet(payment);
                        yield IdempotentResponse.of(200, PaymentResponse.from(payment));
                    }
                    case ProviderResult.Declined d -> declined("capture", payment, d);
                };
            }
        };
    }

    /** Refund: as {@link #captureOperation}. The amount is reserved before the provider hears of it. */
    public IdempotentOperation<PaymentResponse, ProviderResult> refundOperation(UUID id, Money amount) {
        return new IdempotentOperation<>() {
            @Override
            public UUID prepare() {
                lock(id).beginRefund(amount);
                return id;
            }

            @Override
            public ProviderResult callExternal(UUID paymentId, String idempotencyKey) {
                Payment payment = payments.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
                String providerKey = ProviderIdempotencyKeys.forOperation("refund", idempotencyKey);
                return callProvider("refund", payment, provider ->
                        provider.refund(new RefundRequest(paymentId, payment.providerReference(), amount, providerKey)));
            }

            @Override
            public IdempotentResponse<PaymentResponse> complete(UUID paymentId, ProviderResult result) {
                Payment payment = lock(paymentId);
                return switch (result) {
                    case ProviderResult.Succeeded s -> {
                        payment.refund(amount, clock.instant());
                        outbox.record(payment);
                        yield IdempotentResponse.of(200, PaymentResponse.from(payment));
                    }
                    case ProviderResult.Declined d -> declined("refund", payment, d);
                };
            }
        };
    }

    /**
     * A capture webhook can confirm the capture while this request is still waiting on the provider. The
     * payment is then already CAPTURED (and the event already recorded): nothing is left to do, and
     * capturing again would be an invalid transition.
     */
    private void captureIfNotYet(Payment payment) {
        if (payment.status() != PaymentStatus.CAPTURED) {
            payment.capture(clock.instant());
            outbox.record(payment);
        }
    }

    private Payment lock(UUID id) {
        return payments.findForUpdate(id).orElseThrow(() -> new PaymentNotFoundException(id));
    }

    /** The provider recorded on the payment (not today's routing rules) makes the call; no transaction is open. */
    private ProviderResult callProvider(String operation, Payment payment, Function<PaymentProvider, ProviderResult> call) {
        PaymentProvider provider = router.byName(payment.provider());
        try {
            return call.apply(provider);
        } catch (ProviderRejectedException e) {
            log.error("Provider {} rejected {} of payment {}: {}", provider.name(), operation, payment.id(), e.getMessage());
            return new ProviderResult.Declined("provider_rejected", "The payment provider rejected the request");
        }
        // ProviderUnavailableException is deliberately not caught: the outcome is unknown, so the key stays
        // open and the reservation stays in place until a retry with the same key resolves it.
    }

    /**
     * The provider said no. Nothing changed there, so the payment keeps its status and is freed for another
     * attempt. The refusal is stored against this key as a 422, so a replay does not ask the provider again
     * (use a new key to try again). The decline code is logged, not yet returned to the client.
     */
    private IdempotentResponse<PaymentResponse> declined(String operation, Payment payment, ProviderResult.Declined d) {
        if (ProviderResult.Declined.ALREADY_REFUNDED.equals(d.code())) {
            // We think there is something left to refund and the provider says there is not. We cannot know
            // what it refunded, so do not guess at amounts: refuse, and make noise for reconciliation.
            log.error("DIVERGENCE: provider {} reports payment {} fully refunded, but we have {} of {} refunded",
                    payment.provider(), payment.id(), payment.refundedAmount(), payment.amount());
        } else {
            log.warn("Provider {} declined {} of payment {}: {}", payment.provider(), operation, payment.id(), d.code());
        }
        payment.abandonPendingOperation();
        return IdempotentResponse.of(422, PaymentResponse.from(payment));
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id).orElseThrow(() -> new PaymentNotFoundException(id));
    }
}
