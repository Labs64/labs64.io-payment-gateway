package io.labs64.paymentgateway.idempotency;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.labs64.paymentgateway.service.IdempotencyService;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.exception.UnsupportedIdempotencyContentTypeException;
import jakarta.servlet.http.HttpServletRequestWrapper;
import io.labs64.paymentgateway.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import io.labs64.authcontext.core.AuthContext;
import io.labs64.authcontext.core.AuthContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdempotencyInterceptorTest {

    private final IdempotencyService service = mock(IdempotencyService.class);
    private final IdempotencyInterceptor interceptor = new IdempotencyInterceptor(service, objectMapper());

    @AfterEach
    void tearDown() {
        AuthContextHolder.clear();
    }

    @Test
    void skipsNonIdempotentHandlerMethods() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "idk-1");

        final boolean result = interceptor.preHandle(
                request,
                new MockHttpServletResponse(),
                new HandlerMethod(new Handler(), "nonIdempotent"));

        assertThat(result).isTrue();
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void skipsWhenIdempotencyKeyIsMissing() throws Exception {
        authenticate();

        final boolean result = interceptor.preHandle(
                request(),
                new MockHttpServletResponse(),
                new HandlerMethod(new Handler(), "idempotent"));

        assertThat(result).isTrue();
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void storesContextAndContinuesWhenNoCachedResponseExists() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "idk-1");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/payments/{paymentId}/pay");
        when(service.startOrReplay(any())).thenReturn(Optional.empty());

        final boolean result = interceptor.preHandle(
                new CachedBodyHttpServletRequest(request, new byte[0]),
                new MockHttpServletResponse(),
                new HandlerMethod(new Handler(), "idempotent"));

        final Object requestContextAttribute = request.getAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);

        assertThat(result).isTrue();
        assertThat(requestContextAttribute)
                .isInstanceOf(IdempotencyContext.class)
                .extracting("tenantId", "idempotencyKey")
                .containsExactly("tenant-a", "idk-1");
    }

    @Test
    void writesCachedResponseAndStopsHandlerExecution() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "idk-1");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final HttpHeaders headers = new HttpHeaders();
        headers.add("Location", "/payments/123");
        headers.add("X-Correlation-ID", "old-correlation");
        headers.add("Access-Control-Allow-Origin", "https://old.example");
        response.addHeader("X-Correlation-ID", "current-correlation");
        response.addHeader("Access-Control-Allow-Origin", "https://current.example");
        when(service.startOrReplay(any())).thenReturn(Optional.of(new IdempotencyResponse(
                201,
                headers,
                Map.of(
                        "id", "payment-1",
                        "createdAt", OffsetDateTime.parse("2026-06-16T12:32:49Z")))));

        final boolean result = interceptor.preHandle(
                new CachedBodyHttpServletRequest(request, new byte[0]),
                response,
                new HandlerMethod(new Handler(), "idempotent"));

        assertThat(result).isFalse();
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getHeader("Location")).isEqualTo("/payments/123");
        assertThat(response.getHeaders("X-Correlation-ID")).containsExactly("current-correlation");
        assertThat(response.getHeaders("Access-Control-Allow-Origin")).containsExactly("https://current.example");
        assertThat(response.getContentAsString()).contains("payment-1");
        assertThat(response.getContentAsString()).contains("2026-06-16T12:32:49Z");
    }

    @Test
    void rejectsBlankOrMultipleKeys() throws Exception {
        authenticate();
        final MockHttpServletRequest blank = request();
        blank.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "  ");
        final MockHttpServletRequest repeated = request();
        repeated.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "one");
        repeated.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "two");
        final HandlerMethod handler = new HandlerMethod(new Handler(), "idempotent");
        assertThatThrownBy(() -> interceptor.preHandle(blank, new MockHttpServletResponse(), handler))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> interceptor.preHandle(repeated, new MockHttpServletResponse(), handler))
                .isInstanceOf(ValidationException.class);
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void requiresCachedBodyAndAcceptsNestedServletWrappers() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        final HandlerMethod handler = new HandlerMethod(new Handler(), "idempotent");
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(), handler))
                .isInstanceOf(IllegalStateException.class);
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        assertThat(interceptor.preHandle(new HttpServletRequestWrapper(
                        new CachedBodyHttpServletRequest(request, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8))),
                new MockHttpServletResponse(), handler)).isTrue();
    }

    @Test
    void refusesFinalIdempotentMethodBeforeStartingAnOperation() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(new Handler(), "finalIdempotent")))
                .isInstanceOf(IllegalStateException.class);
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void refusesStreamingAndDirectResponsesBeforeStartingAnOperation() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        final Handler handler = new Handler();
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(handler, "stream"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(handler, "direct", jakarta.servlet.http.HttpServletResponse.class)))
                .isInstanceOf(IllegalStateException.class);
        verify(service, never()).startOrReplay(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "application/x-www-form-urlencoded", "multipart/form-data; boundary=example", "multipart/mixed; boundary=example"})
    void refusesFormAndMultipartBodiesBeforeStartingAnOperation(final String contentType) throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        request.setContentType(contentType);
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(new Handler(), "idempotent")))
                .isInstanceOf(UnsupportedIdempotencyContentTypeException.class);
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void refusesInheritedMethodDeclaredOutsideControllerBeforeStartingAnOperation() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(new InheritedHandler(), "inherited")))
                .isInstanceOf(IllegalStateException.class);
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void refusesDefaultInterfaceMethodBeforeStartingAnOperation() throws Exception {
        authenticate();
        final MockHttpServletRequest request = request();
        request.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "key");
        assertThatThrownBy(() -> interceptor.preHandle(request, new MockHttpServletResponse(),
                new HandlerMethod(new DefaultMethodHandler(), "defaultOperation")))
                .isInstanceOf(IllegalStateException.class);
        verify(service, never()).startOrReplay(any());
    }

    @Test
    void afterCompletionReleasesExplicitlyRetryableConflict() {
        final MockHttpServletRequest request = request();
        final IdempotencyContext context = new IdempotencyContext("tenant-a", "key", "hash", "owner",
                new IdempotencyOperation("POST", "/example"));
        request.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE, context);
        request.setAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE, true);
        request.setAttribute(IdempotencyResponseBodyAdvice.RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE, true);

        interceptor.afterCompletion(request, new MockHttpServletResponse(), new Handler(), null);

        verify(service).release(context);
        verify(service, never()).complete(any(), any());
        assertThat(request.getAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE)).isNull();
    }

    @Test
    void replayLogsOnlyMatchedRouteAndNeverFallbackUriOrKey() throws Exception {
        authenticate();
        final MockHttpServletRequest raw = new MockHttpServletRequest("POST", "/payments/secret-path/pay");
        raw.addHeader(IdempotencyInterceptor.IDEMPOTENCY_KEY_HEADER, "secret-key");
        final CachedBodyHttpServletRequest request =
                new CachedBodyHttpServletRequest(raw, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(service.startOrReplay(any())).thenReturn(Optional.of(new IdempotencyResponse(200, new HttpHeaders(), null)));
        try (LogCapture logs = new LogCapture(IdempotencyInterceptor.class)) {
            interceptor.preHandle(request, new MockHttpServletResponse(), new HandlerMethod(new Handler(), "idempotent"));
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/payments/{id}/pay");
            interceptor.preHandle(request, new MockHttpServletResponse(), new HandlerMethod(new Handler(), "idempotent"));
            assertThat(logs.output()).contains("route=unknown", "route=/payments/{id}/pay", "tenantId=tenant-a")
                    .doesNotContain("secret-path", "secret-key");
        }
    }

    private static MockHttpServletRequest request() {
        return new MockHttpServletRequest("POST", "/api/v1/payments/123/pay");
    }

    private static void authenticate() {
        AuthContextHolder.set(new AuthContext("test-user", "tenant-a",
                java.util.Set.of("payment:read"), "test-request-id"));
    }

    private static ObjectMapper objectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @RestController
    @SuppressWarnings("unused")
    private static class Handler {
        @IdempotentOperation
        public void idempotent() {
        }

        public void nonIdempotent() {
        }

        @IdempotentOperation
        public final void finalIdempotent() {
        }

        @IdempotentOperation
        public org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody stream() {
            return output -> { };
        }

        @IdempotentOperation
        public void direct(final jakarta.servlet.http.HttpServletResponse response) {
        }
    }

    private static class BaseHandler {
        @IdempotentOperation
        public void inherited() { }
    }

    @RestController
    private static class InheritedHandler extends BaseHandler { }

    private interface DefaultOperation {
        @IdempotentOperation
        default void defaultOperation() { }
    }

    @RestController
    private static class DefaultMethodHandler implements DefaultOperation { }
}
