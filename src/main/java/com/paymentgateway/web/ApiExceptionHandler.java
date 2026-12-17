package com.paymentgateway.web;

import com.paymentgateway.idempotency.IdempotencyKeyReuseException;
import com.paymentgateway.idempotency.IdempotentRequestInProgressException;
import com.paymentgateway.payment.InvalidPaymentRequestException;
import com.paymentgateway.payment.InvalidPaymentStateTransitionException;
import com.paymentgateway.payment.PaymentDomainException;
import com.paymentgateway.payment.PaymentNotFoundException;
import com.paymentgateway.payment.PaymentOperationInProgressException;
import com.paymentgateway.provider.ProviderUnavailableException;
import com.paymentgateway.webhook.InvalidWebhookPayloadException;
import com.paymentgateway.webhook.InvalidWebhookSignatureException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps domain errors to RFC 7807 problem responses. Framework errors (bad JSON, missing header,
 * validation) are handled by the base class, also as problem+json with 400.
 *
 * <p>Each problem carries a stable machine-readable {@code code}; {@code detail} is for humans.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(PaymentNotFoundException.class)
    ResponseEntity<ProblemDetail> notFound(PaymentNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "payment_not_found", e.getMessage());
    }

    @ExceptionHandler(InvalidPaymentRequestException.class)
    ResponseEntity<ProblemDetail> invalidRequest(InvalidPaymentRequestException e) {
        return problem(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage());
    }

    @ExceptionHandler(InvalidPaymentStateTransitionException.class)
    ResponseEntity<ProblemDetail> invalidTransition(InvalidPaymentStateTransitionException e) {
        return problem(HttpStatus.CONFLICT, "invalid_state_transition", e.getMessage());
    }

    /** A different capture or refund of this payment is still awaiting the provider. Retry shortly. */
    @ExceptionHandler(PaymentOperationInProgressException.class)
    ResponseEntity<ProblemDetail> paymentOperationInProgress(PaymentOperationInProgressException e) {
        return problem(HttpStatus.CONFLICT, "payment_operation_in_progress", e.getMessage());
    }

    /** Remaining business-rule violations: over-refund, currency mismatch, ... */
    @ExceptionHandler(PaymentDomainException.class)
    ResponseEntity<ProblemDetail> businessRule(PaymentDomainException e) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "business_rule_violation", e.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReuseException.class)
    ResponseEntity<ProblemDetail> keyReuse(IdempotencyKeyReuseException e) {
        return problem(HttpStatus.CONFLICT, "idempotency_key_reuse", e.getMessage());
    }

    /** Same key, same request, but another attempt still owns it. Retry later with the same key. */
    @ExceptionHandler(IdempotentRequestInProgressException.class)
    ResponseEntity<ProblemDetail> requestInProgress(IdempotentRequestInProgressException e) {
        return problem(HttpStatus.CONFLICT, "idempotency_request_in_progress", e.getMessage());
    }

    /**
     * The provider could not be reached or did not answer in time. The payment may or may not have been
     * authorized there; retrying with the same Idempotency-Key is safe and resolves it.
     */
    @ExceptionHandler(ProviderUnavailableException.class)
    ResponseEntity<ProblemDetail> providerUnavailable(ProviderUnavailableException e) {
        return problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                "provider_unavailable",
                "The payment provider is unavailable; retry with the same Idempotency-Key");
    }

    /** Deliberately says nothing about why: that would tell a forger which part to fix. The reason is in our log. */
    @ExceptionHandler(InvalidWebhookSignatureException.class)
    ResponseEntity<ProblemDetail> invalidWebhookSignature(InvalidWebhookSignatureException e) {
        return problem(HttpStatus.UNAUTHORIZED, "invalid_webhook_signature", "The webhook signature is invalid");
    }

    @ExceptionHandler(InvalidWebhookPayloadException.class)
    ResponseEntity<ProblemDetail> invalidWebhookPayload(InvalidWebhookPayloadException e) {
        return problem(HttpStatus.BAD_REQUEST, "invalid_webhook_payload", e.getMessage());
    }

    /** Backstop for the @Version check; the row lock normally serialises concurrent changes first. */
    @ExceptionHandler({ObjectOptimisticLockingFailureException.class, CannotAcquireLockException.class})
    ResponseEntity<ProblemDetail> concurrentModification(Exception e) {
        return problem(
                HttpStatus.CONFLICT, "concurrent_modification", "The payment was modified concurrently; retry");
    }

    /** Framework errors (missing header, bad JSON, validation) get a {@code code} too, like every other error. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, status, request);
        if (response != null && response.getBody() instanceof ProblemDetail pd && status.is4xxClientError()) {
            pd.setProperty("code", "invalid_request");
        }
        return response;
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setProperty("code", code);
        return ResponseEntity.status(status).body(problem);
    }
}
