package io.labs64.paymentgateway.idempotency;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks controller endpoints protected by the HTTP idempotency layer.
 * Methods must be non-final and declared on an explicitly annotated controller.
 * Form/multipart input and streaming or direct servlet responses are unsupported.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface IdempotentOperation {
}
