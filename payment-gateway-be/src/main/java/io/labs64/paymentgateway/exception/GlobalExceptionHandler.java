package io.labs64.paymentgateway.exception;

import java.time.OffsetDateTime;

import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.idempotency.IdempotencyResponseBodyAdvice;
import io.labs64.paymentgateway.message.ProviderExecutionMessages;
import io.labs64.paymentgateway.message.ValidationMessages;
import io.labs64.paymentgateway.model.ErrorCode;
import io.labs64.paymentgateway.model.ErrorResponse;
import io.labs64.paymentgateway.psp.spi.ProviderException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Global exception handler for the Payment Gateway API.
 * Converts exceptions to the standard {@link ErrorResponse} model.
 * Consistent with checkout and auditflow error handling patterns.
 */
@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ValidationMessages msg;
    private final ProviderExecutionMessages providerExecutionMessages;

    @ExceptionHandler(PaymentInProgressException.class)
    public ResponseEntity<ErrorResponse> handlePaymentInProgressException(
            final PaymentInProgressException ex, final HttpServletRequest request) {
        request.setAttribute(IdempotencyResponseBodyAdvice.RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE, true);

        final ResponseEntity<ErrorResponse> response = buildResponse(ex.getStatus(), ex.getErrorCode(), ex.getMessage());
        return ResponseEntity.status(ex.getStatus()).header("Retry-After", "1")
                .header("Cache-Control", "no-store").body(response.getBody());
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApiException(final ApiException ex) {
        log.warn("API error: code={}, status={}, exceptionType={}", ex.getErrorCode(), ex.getStatus().value(), ex.getClass().getName());
        return buildResponse(ex.getStatus(), ex.getErrorCode(), ex.getMessage());
    }

    @ExceptionHandler(PreExecutionValidationException.class)
    public ResponseEntity<ErrorResponse> handlePreExecutionValidationException(
            final PreExecutionValidationException ex, final HttpServletRequest request) {
        request.setAttribute(IdempotencyResponseBodyAdvice.RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE, true);
        return buildResponse(ex.getStatus(), ex.getErrorCode(), ex.getMessage());
    }

    @ExceptionHandler(ProviderValidationException.class)
    public ResponseEntity<ErrorResponse> handleProviderValidationException(final ProviderValidationException ex) {
        log.warn("Payment provider validation error: reason={}", ex.reason());
        return buildResponse(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, ex.getMessage());
    }

    @ExceptionHandler(WebhookRejectedException.class)
    public ResponseEntity<ErrorResponse> handleWebhookRejectedException(final WebhookRejectedException ex) {
        log.warn("Provider webhook rejected: reason={}", ex.reason());
        return buildResponse(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, ex.getMessage());
    }

    @ExceptionHandler(ProviderExecutionException.class)
    public ResponseEntity<ErrorResponse> handleProviderExecutionException(final ProviderExecutionException ex) {
        log.error("Payment provider execution error: failure={}, details={}", ex.failure(), SafeExceptionDetails.describe(ex));
        return buildResponse(HttpStatus.BAD_GATEWAY, ErrorCode.PSP_ERROR, providerExecutionMessages.message(ex.failure()));
    }

    @ExceptionHandler(ProviderException.class)
    public ResponseEntity<ErrorResponse> handleProviderException(final ProviderException ex) {
        log.error("Unexpected payment provider error: details={}", SafeExceptionDetails.describe(ex));
        return buildResponse(HttpStatus.BAD_GATEWAY, ErrorCode.PSP_ERROR, providerExecutionMessages.unexpected());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(final MethodArgumentNotValidException ex) {
        final FieldError firstError = ex.getBindingResult().getFieldErrors().stream().findFirst().orElse(null);
        final String message = firstError != null
                ? msg.invalidField(firstError.getField(), firstError.getDefaultMessage())
                : msg.failed();

        log.warn("Request validation error: constraint={}", firstError != null ? safeConstraint(firstError.getCode()) : "unknown");
        return buildResponse(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableRequest(final HttpMessageNotReadableException ex) {
        log.warn("Request body could not be read");
        return buildResponse(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, msg.failed());
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolationException(final ConstraintViolationException ex) {
        final String message = ex.getConstraintViolations().stream()
                .findFirst()
                .map(v -> msg.invalidField(String.valueOf(v.getPropertyPath()), v.getMessage()))
                .orElse(msg.failed());

        log.warn("Request constraint violation");
        return buildResponse(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, message);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResourceFoundException(final NoResourceFoundException ex) {
        final String message = msg.endpointNotFound(ex.getResourcePath());

        log.warn("Endpoint not found");
        return buildResponse(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, message);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(final Exception ex) {
        log.error("Unexpected error: details={}", SafeExceptionDetails.describe(ex));
        return buildResponse(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred.");
    }

    private ResponseEntity<ErrorResponse> buildResponse(final HttpStatus status, final ErrorCode code,
            final String message) {
        final ErrorResponse error = new ErrorResponse();
        error.setCode(code);
        error.setMessage(message);
        error.setTimestamp(OffsetDateTime.now());
        CorrelationContextHolder.get().ifPresent(error::setTraceId);

        return ResponseEntity.status(status).body(error);
    }

    private String safeConstraint(final String code) {
        return code != null && java.util.Set.of("NotNull", "NotBlank", "NotEmpty", "Size", "Min", "Max",
                "Positive", "PositiveOrZero", "Pattern", "Email", "Valid").contains(code) ? code : "unknown";
    }
}
