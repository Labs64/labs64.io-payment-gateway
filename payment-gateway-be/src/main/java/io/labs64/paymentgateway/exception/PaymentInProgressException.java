package io.labs64.paymentgateway.exception;

/** A transient conflict: no provider call was started by this request. */
public class PaymentInProgressException extends ConflictException {
    public PaymentInProgressException(final String message) {
        super(message);
    }
}
