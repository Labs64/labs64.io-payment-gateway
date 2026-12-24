package io.labs64.paymentgateway.exception;

import io.labs64.paymentgateway.model.ErrorCode;
import org.springframework.http.HttpStatus;

public class IdempotencyOutcomeUnknownException extends ApiException {

    public IdempotencyOutcomeUnknownException(final String message) {
        super(message, HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_OUTCOME_UNKNOWN);
    }
}
