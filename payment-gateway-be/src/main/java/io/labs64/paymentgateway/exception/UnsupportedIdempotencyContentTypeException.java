package io.labs64.paymentgateway.exception;

import io.labs64.paymentgateway.model.ErrorCode;
import org.springframework.http.HttpStatus;

/** Request bodies parsed by the servlet container cannot be fingerprinted safely. */
public class UnsupportedIdempotencyContentTypeException extends ApiException {
    public UnsupportedIdempotencyContentTypeException() {
        super("Idempotency does not support form or multipart request bodies.",
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, ErrorCode.VALIDATION_ERROR);
    }
}
