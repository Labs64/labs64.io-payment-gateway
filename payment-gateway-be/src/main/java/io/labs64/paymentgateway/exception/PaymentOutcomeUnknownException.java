package io.labs64.paymentgateway.exception;

import io.labs64.paymentgateway.model.ErrorCode;
import org.springframework.http.HttpStatus;

/** The provider may have acted, so this conflict must not release an idempotency record. */
public class PaymentOutcomeUnknownException extends ApiException {
    public PaymentOutcomeUnknownException(final String message) {
        super(message, HttpStatus.CONFLICT, ErrorCode.PAYMENT_OUTCOME_UNKNOWN);
    }
}
