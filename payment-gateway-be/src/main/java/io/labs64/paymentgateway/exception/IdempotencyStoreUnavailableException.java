package io.labs64.paymentgateway.exception;

import io.labs64.paymentgateway.model.ErrorCode;
import org.springframework.http.HttpStatus;

public class IdempotencyStoreUnavailableException extends ApiException {

    public IdempotencyStoreUnavailableException(final String message, final Throwable cause) {
        super(message, HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.INTERNAL_ERROR, cause);
    }
}
