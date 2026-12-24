package io.labs64.paymentgateway.idempotency;

import io.labs64.paymentgateway.service.IdempotencyService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.validation.beanvalidation.MethodValidationAdapter;
import org.springframework.validation.annotation.ValidationAnnotationUtils;
import org.springframework.http.ResponseEntity;

/** Marks execution after Spring has resolved and validated controller arguments. */
@Aspect
@Component
public class IdempotencyExecutionAspect {

    public static final String EXECUTING_ATTRIBUTE = IdempotencyExecutionAspect.class.getName() + ".executing";

    private final IdempotencyService idempotencyService;
    private final MethodValidationAdapter methodValidation;

    public IdempotencyExecutionAspect(final IdempotencyService idempotencyService, final Validator validator) {
        this.idempotencyService = idempotencyService;
        this.methodValidation = new MethodValidationAdapter(validator);
    }

    @Around("within(@org.springframework.web.bind.annotation.RestController *) || within(@org.springframework.stereotype.Controller *)")
    public Object execute(final ProceedingJoinPoint invocation) throws Throwable {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return invocation.proceed();
        }

        final HttpServletRequest request = attributes.getRequest();
        final Object context = request.getAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);

        if (context instanceof IdempotencyContext idempotencyContext
                && !Boolean.TRUE.equals(request.getAttribute(EXECUTING_ATTRIBUTE))) {
            // Method-validation advice may be nested inside this proxy. Validate
            // arguments with the same Spring adapter before marking execution.
            final var method = ((MethodSignature) invocation.getSignature()).getMethod();
            final var groups = ValidationAnnotationUtils.determineValidationGroups(invocation.getTarget(), method);
            final var violations = methodValidation.invokeValidatorForArguments(
                    invocation.getTarget(), method, invocation.getArgs(), groups);

            if (!violations.isEmpty()) {
                throw new ConstraintViolationException(violations);
            }

            idempotencyService.beginExecution(idempotencyContext);
            request.setAttribute(EXECUTING_ATTRIBUTE, true);
            final Object result = invocation.proceed();

            if (result instanceof ResponseEntity<?> response && response.getBody() == null) {
                try {
                    idempotencyService.complete(idempotencyContext, new IdempotencyResponse(
                            response.getStatusCode().value(), IdempotencyHeaders.replayable(response.getHeaders()), null));
                } finally {
                    // A failure must not be stored again by the exception handler.
                    request.removeAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);
                }
            }
            return result;
        }

        return invocation.proceed();
    }
}
