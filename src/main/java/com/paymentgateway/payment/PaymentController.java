package com.paymentgateway.payment;

import com.paymentgateway.idempotency.IdempotencyService;
import com.paymentgateway.idempotency.IdempotentResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Every mutating endpoint requires an {@code Idempotency-Key} header. Request validation runs before
 * the key is claimed, so a malformed request never consumes a key.
 */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final PaymentService payments;
    private final IdempotencyService idempotency;

    public PaymentController(PaymentService payments, IdempotencyService idempotency) {
        this.payments = payments;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) @NotBlank @Size(max = 255) String key,
            @Valid @RequestBody CreatePaymentRequest body,
            HttpServletRequest request) {
        Money amount = body.toMoney();
        return respond(idempotency.execute(
                key,
                request.getMethod(),
                request.getRequestURI(),
                body,
                PaymentResponse.class,
                payments.createOperation(amount, body.paymentMethodToken())));
    }

    @PostMapping("/{id}/capture")
    public ResponseEntity<PaymentResponse> capture(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) @NotBlank @Size(max = 255) String key,
            @PathVariable UUID id,
            HttpServletRequest request) {
        return respond(idempotent(key, request, null, () -> ok(payments.capture(id))));
    }

    @PostMapping("/{id}/refund")
    public ResponseEntity<PaymentResponse> refund(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) @NotBlank @Size(max = 255) String key,
            @PathVariable UUID id,
            @Valid @RequestBody RefundRequest body,
            HttpServletRequest request) {
        Money amount = body.toMoney();
        return respond(idempotent(key, request, body, () -> ok(payments.refund(id, amount))));
    }

    /** Reads are naturally idempotent, so no key is needed. */
    @GetMapping("/{id}")
    public PaymentResponse get(@PathVariable UUID id) {
        return PaymentResponse.from(payments.get(id));
    }

    private IdempotentResponse<PaymentResponse> idempotent(
            String key,
            HttpServletRequest request,
            Object body,
            Supplier<IdempotentResponse<PaymentResponse>> action) {
        return idempotency.execute(
                key, request.getMethod(), request.getRequestURI(), body, PaymentResponse.class, action);
    }

    private static IdempotentResponse<PaymentResponse> ok(Payment p) {
        return IdempotentResponse.of(200, PaymentResponse.from(p));
    }

    private static ResponseEntity<PaymentResponse> respond(IdempotentResponse<PaymentResponse> response) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status());
        if (response.replayed()) {
            builder.header(REPLAYED_HEADER, "true");
        }
        return builder.body(response.body());
    }
}
