package io.labs64.paymentgateway.idempotency;

import java.time.OffsetDateTime;
import java.util.Map;
import java.math.BigDecimal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.labs64.paymentgateway.service.IdempotencyService;
import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.IdempotencyConflictException;
import io.labs64.paymentgateway.model.ErrorCode;
import io.labs64.paymentgateway.model.ErrorResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class IdempotencyResponseBodyAdviceTest {

    private final IdempotencyService service = mock(IdempotencyService.class);
    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @AfterEach
    void clearCorrelation() {
        CorrelationContextHolder.clear();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void completionConflictWhileWritingErrorKeepsStandardErrorAndTrace(final boolean hashConflict) {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        servletResponse.setStatus(500);
        final IdempotencyContext context = new IdempotencyContext("tenant", "key", "hash", "owner",
                new IdempotencyOperation("POST", "/example"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        servletRequest.setAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE, true);
        CorrelationContextHolder.set("trace-123");
        final RuntimeException failure = hashConflict
                ? new IdempotencyConflictException("different request") : new ConflictException("stale owner");
        org.mockito.Mockito.doThrow(failure).when(service).complete(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        final var advice = new IdempotencyResponseBodyAdvice(service, objectMapper);

        final Object result = advice.beforeBodyWrite(new ErrorResponse().code(ErrorCode.INTERNAL_ERROR),
                mock(MethodParameter.class), MediaType.APPLICATION_JSON, JacksonJsonHttpMessageConverter.class,
                new ServletServerHttpRequest(servletRequest), new ServletServerHttpResponse(servletResponse));

        assertThat(result).isInstanceOf(ErrorResponse.class);
        final ErrorResponse error = (ErrorResponse) result;
        assertThat(error.getCode()).isEqualTo(hashConflict ? ErrorCode.IDEMPOTENCY_CONFLICT : ErrorCode.CONFLICT);
        assertThat(error.getTraceId()).isEqualTo("trace-123");
        assertThat(servletResponse.getStatus()).isEqualTo(409);
        assertThat(servletRequest.getAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE)).isNull();
    }

    @Test
    void releasesOwnIdempotencyRecordInsteadOfCachingPaymentInProgress() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        servletResponse.setStatus(409);
        final IdempotencyContext context = new IdempotencyContext("tenant-a", "key", "hash", "owner",
                new IdempotencyOperation("POST", "/payments/{paymentId}/pay"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        servletRequest.setAttribute(IdempotencyResponseBodyAdvice.RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE, true);
        final IdempotencyResponseBodyAdvice advice = new IdempotencyResponseBodyAdvice(service, objectMapper);
        final Object body = Map.of("message", "Payment is being processed");

        assertThat(advice.beforeBodyWrite(body, mock(MethodParameter.class), MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter.class, new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(servletResponse))).isSameAs(body);

        verify(service).release(context);
        verify(service, never()).complete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void completesIdempotencyRecordWhenRequestHasContext() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        servletResponse.setStatus(201);
        final IdempotencyContext context = new IdempotencyContext(
                "tenant-a",
                "idk-1",
                "hash-1",
                "execution-1",
                new IdempotencyOperation("POST", "/api/v1/payments/{paymentId}/pay"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        servletRequest.setAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE, true);
        final IdempotencyResponseBodyAdvice advice = new IdempotencyResponseBodyAdvice(service, objectMapper);

        final Object body = Map.of("id", "payment-1");
        final Object result = advice.beforeBodyWrite(
                body,
                mock(MethodParameter.class),
                MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter.class,
                new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(servletResponse));

        final ArgumentCaptor<IdempotencyResponse> responseCaptor = ArgumentCaptor.forClass(IdempotencyResponse.class);
        verify(service).complete(org.mockito.ArgumentMatchers.eq(context), responseCaptor.capture());
        assertThat(result).isSameAs(body);
        assertThat(responseCaptor.getValue().status()).isEqualTo(201);
        assertThat(responseCaptor.getValue().body()).isEqualTo(body);
    }

    @Test
    void storesOffsetDateTimeAsIsoString() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        final IdempotencyContext context = new IdempotencyContext(
                "tenant-a",
                "idk-1",
                "hash-1",
                "execution-1",
                new IdempotencyOperation("POST", "/api/v1/payments/{paymentId}/pay"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        servletRequest.setAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE, true);
        final IdempotencyResponseBodyAdvice advice = new IdempotencyResponseBodyAdvice(service, objectMapper);

        final Object body = Map.of("createdAt", OffsetDateTime.parse("2026-06-26T10:20:30Z"));
        advice.beforeBodyWrite(
                body,
                mock(MethodParameter.class),
                MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter.class,
                new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(servletResponse));

        final ArgumentCaptor<IdempotencyResponse> responseCaptor = ArgumentCaptor.forClass(IdempotencyResponse.class);
        verify(service).complete(org.mockito.ArgumentMatchers.eq(context), responseCaptor.capture());
        assertThat(responseCaptor.getValue().body())
                .isEqualTo(Map.of("createdAt", "2026-06-26T10:20:30Z"));
    }

    @Test
    void preservesDecimalPrecisionBeforeSavingResponse() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final IdempotencyContext context = new IdempotencyContext("tenant-a", "key", "hash", "owner",
                new IdempotencyOperation("POST", "/example"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        servletRequest.setAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE, true);
        final var advice = new IdempotencyResponseBodyAdvice(service, objectMapper);
        final BigDecimal amount = new BigDecimal("123456789.12345678901234567890123456789");

        advice.beforeBodyWrite(Map.of("amount", amount), mock(MethodParameter.class), MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter.class, new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(new MockHttpServletResponse()));

        final ArgumentCaptor<IdempotencyResponse> captured = ArgumentCaptor.forClass(IdempotencyResponse.class);
        verify(service).complete(org.mockito.ArgumentMatchers.eq(context), captured.capture());
        assertThat(((Map<?, ?>) captured.getValue().body()).get("amount")).isEqualTo(amount);
    }

    @Test
    void doesNothingWhenRequestHasNoContext() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final IdempotencyResponseBodyAdvice advice = new IdempotencyResponseBodyAdvice(service, objectMapper);

        final Object body = Map.of("id", "payment-1");
        final Object result = advice.beforeBodyWrite(
                body,
                mock(MethodParameter.class),
                MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter.class,
                new ServletServerHttpRequest(servletRequest),
                new ServletServerHttpResponse(new MockHttpServletResponse()));

        assertThat(result).isSameAs(body);
        verify(service, never()).complete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void releasesReservationWhenValidationFailsBeforeExecution() {
        final MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        final MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        servletResponse.setStatus(400);
        final IdempotencyContext context = new IdempotencyContext("tenant-a", "key", "hash", "owner",
                new IdempotencyOperation("POST", "/payments/{paymentId}/pay"));
        servletRequest.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        final IdempotencyResponseBodyAdvice advice = new IdempotencyResponseBodyAdvice(service, objectMapper);

        advice.beforeBodyWrite(Map.of("message", "Invalid request"), mock(MethodParameter.class),
                MediaType.APPLICATION_JSON, JacksonJsonHttpMessageConverter.class,
                new ServletServerHttpRequest(servletRequest), new ServletServerHttpResponse(servletResponse));

        verify(service).release(context);
        verify(service, never()).complete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
