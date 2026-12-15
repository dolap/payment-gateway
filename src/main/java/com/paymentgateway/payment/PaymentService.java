package com.paymentgateway.payment;

import com.paymentgateway.idempotency.IdempotentOperation;
import com.paymentgateway.idempotency.IdempotentResponse;
import com.paymentgateway.provider.AuthorizeRequest;
import com.paymentgateway.provider.PaymentProvider;
import com.paymentgateway.provider.ProviderRejectedException;
import com.paymentgateway.provider.ProviderResult;
import com.paymentgateway.provider.ProviderRouter;
import java.time.Clock;
import java.util.UUID;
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

    public PaymentService(PaymentRepository payments, ProviderRouter router, Clock clock) {
        this.payments = payments;
        this.router = router;
        this.clock = clock;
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
        return payments.save(payment).id();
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
        return payment;
    }

    @Transactional
    public Payment capture(UUID id) {
        Payment payment = payments.findForUpdate(id).orElseThrow(() -> new PaymentNotFoundException(id));
        payment.capture(clock.instant());
        return payment;
    }

    @Transactional
    public Payment refund(UUID id, Money amount) {
        Payment payment = payments.findForUpdate(id).orElseThrow(() -> new PaymentNotFoundException(id));
        payment.refund(amount, clock.instant());
        return payment;
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id).orElseThrow(() -> new PaymentNotFoundException(id));
    }
}
