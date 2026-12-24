package io.labs64.paymentgateway.exception;

import java.util.Objects;

import io.labs64.paymentgateway.message.ProviderExecutionMessages;
import io.labs64.paymentgateway.testsupport.LogCapture;
import io.labs64.paymentgateway.message.ValidationMessages;
import io.labs64.paymentgateway.model.ErrorCode;
import io.labs64.paymentgateway.model.ErrorResponse;
import io.labs64.paymentgateway.psp.spi.ProviderException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.psp.spi.ProviderValidationReason;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import io.labs64.paymentgateway.psp.spi.WebhookRejectionReason;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalExceptionHandlerTest {

    private final ProviderExecutionMessages providerExecutionMessages = mock(ProviderExecutionMessages.class);
    private final ValidationMessages validationMessages = mock(ValidationMessages.class);
    private final GlobalExceptionHandler handler =
            new GlobalExceptionHandler(validationMessages, providerExecutionMessages);

    @Test
    void unreadableBodyReturnsValidationErrorWithoutExposingPayload() {
        when(validationMessages.failed()).thenReturn("Invalid request.");
        final HttpMessageNotReadableException exception = mock(HttpMessageNotReadableException.class);
        assertError(handler.handleUnreadableRequest(exception), HttpStatus.BAD_REQUEST,
                ErrorCode.VALIDATION_ERROR, "Invalid request.");
    }

    @Test
    void providerValidationExceptionReturnsBadRequest() {
        final ResponseEntity<ErrorResponse> response = handler.handleProviderValidationException(
                new ProviderValidationException("Invalid provider config."));

        assertError(response, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Invalid provider config.");
    }

    @Test
    void providerExecutionExceptionReturnsBadGateway() {
        when(providerExecutionMessages.message(
                ProviderExecutionFailure.UNAVAILABLE))
                .thenReturn("The payment provider did not return a definitive payment result.");
        final ResponseEntity<ErrorResponse> response = handler.handleProviderExecutionException(
                new ProviderExecutionException(
                        ProviderExecutionFailure.UNAVAILABLE,
                        "Provider request failed."));

        assertError(response, HttpStatus.BAD_GATEWAY, ErrorCode.PSP_ERROR,
                "The payment provider did not return a definitive payment result.");
    }

    @Test
    void webhookRejectedExceptionReturnsBadRequest() {
        final ResponseEntity<ErrorResponse> response = handler.handleWebhookRejectedException(
                new WebhookRejectedException("Webhook verification failed."));

        assertError(response, HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR,
                "Webhook verification failed.");
    }

    @Test
    void genericProviderExceptionReturnsBadGateway() {
        when(providerExecutionMessages.unexpected()).thenReturn("An unexpected payment provider error occurred.");
        final ResponseEntity<ErrorResponse> response = handler.handleProviderException(
                new ProviderException("Unexpected provider failure.") { });

        assertError(response, HttpStatus.BAD_GATEWAY, ErrorCode.PSP_ERROR,
                "An unexpected payment provider error occurred.");
    }

    @Test
    void providerAndUnexpectedErrorsDoNotLogMessagesOrNestedCauses() {
        final String secret = "sk_test_sensitive_value";
        final String email = "billing@example.com";
        final String address = "123 Example Street";
        try (LogCapture logs = new LogCapture(GlobalExceptionHandler.class)) {
            handler.handleProviderExecutionException(new ProviderExecutionException(
                    io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure.UNAVAILABLE,
                    secret, new IllegalArgumentException(email + address)));
            handler.handleProviderValidationException(new ProviderValidationException(secret));
            handler.handleGenericException(new IllegalStateException(secret, new RuntimeException(email + address)));
            assertThat(logs.output()).contains("UNAVAILABLE", "IllegalStateException")
                    .doesNotContain(secret, email, address);
        }
    }

    @Test
    void logsControlledReasonsAndSafeCauseLocations() {
        final RuntimeException cause = new RuntimeException("billing@example.com");
        cause.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("io.labs64.paymentgateway.service.PaymentServiceImpl", "pay", "secret-file", 42),
                new StackTraceElement("external.Secret", "secret", "secret-file", 99)
        });
        try (LogCapture logs = new LogCapture(GlobalExceptionHandler.class)) {
            handler.handleProviderValidationException(new ProviderValidationException(
                    ProviderValidationReason.CONFIG_INVALID, "secret-value"));
            handler.handleWebhookRejectedException(new WebhookRejectedException(
                    WebhookRejectionReason.SIGNATURE_MISSING, "secret-value"));
            handler.handleGenericException(new IllegalStateException("secret-value", cause));
            assertThat(logs.output()).contains("reason=CONFIG_INVALID", "reason=SIGNATURE_MISSING",
                    "java.lang.IllegalStateException", "causedBy=java.lang.RuntimeException",
                    "io.labs64.paymentgateway.service.PaymentServiceImpl.pay:42")
                    .doesNotContain("secret-value", "billing@example.com", "secret-file", "external.Secret");
        }
    }

    @Test
    void validationDoesNotLogRejectedValueOrMessage() throws Exception {
        final BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Object(), "payment");
        binding.addError(new FieldError("payment", "billingInfo.email", "secret@example.com", false,
                new String[] {"NotBlank"}, null, "secret message"));
        final MethodParameter parameter = new MethodParameter(GlobalExceptionHandlerTest.class
                .getDeclaredMethod("validationTarget", String.class), 0);
        try (LogCapture logs = new LogCapture(GlobalExceptionHandler.class)) {
            handler.handleValidationException(new MethodArgumentNotValidException(parameter, binding));
            assertThat(logs.output()).contains("constraint=NotBlank")
                    .doesNotContain("secret@example.com", "secret message");
        }
    }

    private void validationTarget(final String value) {
        Objects.requireNonNull(value);
    }

    private static void assertError(
            final ResponseEntity<ErrorResponse> response,
            final HttpStatus status,
            final ErrorCode code,
            final String message) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        final ErrorResponse body = Objects.requireNonNull(response.getBody());
        assertThat(body.getCode()).isEqualTo(code);
        assertThat(body.getMessage()).isEqualTo(message);
    }
}
