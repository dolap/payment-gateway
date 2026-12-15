package com.paymentgateway.payment;

import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application-level payment operations. Methods join the caller's transaction (so the idempotency
 * claim, the payment change and the stored response commit together) or start their own.
 */
@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final Clock clock;

    public PaymentService(PaymentRepository payments, Clock clock) {
        this.payments = payments;
        this.clock = clock;
    }

    @Transactional
    public Payment create(Money amount) {
        Payment payment = Payment.create(amount, clock.instant());
        // PLACEHOLDER: there is no payment provider yet, so a new payment is authorized immediately.
        // The provider phase replaces this with a real authorization call whose outcome decides
        // AUTHORIZED or FAILED (and may leave the payment CREATED while that call is in flight).
        payment.authorize(clock.instant());
        return payments.save(payment);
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
