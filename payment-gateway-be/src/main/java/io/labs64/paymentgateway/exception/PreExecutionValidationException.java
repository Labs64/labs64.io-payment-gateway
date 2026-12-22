package io.labs64.paymentgateway.exception;

/** Validation failed before this request could invoke a payment provider. */
public class PreExecutionValidationException extends ValidationException {
    public PreExecutionValidationException(final RuntimeException cause) {
        super(cause.getMessage());
        initCause(cause);
    }
}
