package com.paymentgateway.payment;

/**
 * Another capture or refund of this payment has been sent (or is about to be sent) to the provider and
 * has not been resolved yet. Retry once it has; the same Idempotency-Key as the outstanding request
 * resumes it.
 */
public class PaymentOperationInProgressException extends PaymentDomainException {

    public PaymentOperationInProgressException(java.util.UUID paymentId, String operation) {
        super("Payment " + paymentId + " already has a " + operation.toLowerCase(java.util.Locale.ROOT)
                + " in progress");
    }
}
