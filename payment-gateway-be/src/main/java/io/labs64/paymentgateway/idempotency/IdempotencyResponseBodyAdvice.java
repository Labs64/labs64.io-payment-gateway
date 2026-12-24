package io.labs64.paymentgateway.idempotency;

import java.time.OffsetDateTime;
import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.exception.ApiException;
import io.labs64.paymentgateway.model.ErrorResponse;
import io.labs64.paymentgateway.service.IdempotencyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

@RestControllerAdvice
@RequiredArgsConstructor
@Slf4j
public class IdempotencyResponseBodyAdvice implements ResponseBodyAdvice<Object> {

    public static final String RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE =
            IdempotencyResponseBodyAdvice.class.getName() + ".releaseIdempotencyRecord";

    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean supports(
            final MethodParameter returnType,
            final Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(
            final Object body,
            final MethodParameter returnType,
            final MediaType selectedContentType,
            final Class<? extends HttpMessageConverter<?>> selectedConverterType,
            final ServerHttpRequest serverHttpRequest,
            final ServerHttpResponse serverHttpResponse) {
        if (!(serverHttpRequest instanceof ServletServerHttpRequest servletRequest)) {
            return body;
        }

        final HttpServletRequest request = servletRequest.getServletRequest();
        final Object context = request.getAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);
        if (context instanceof IdempotencyContext idempotencyContext) {
            if (!Boolean.TRUE.equals(request.getAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE))
                    || Boolean.TRUE.equals(request.getAttribute(RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE))) {
                request.removeAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);
                try {
                    idempotencyService.release(idempotencyContext);
                } catch (RuntimeException failure) {
                    log.warn("Could not release an unfinished idempotency reservation | causeType={}",
                            failure.getClass().getName());
                }
                return body;
            }

            try {
                final HttpHeaders headers = IdempotencyHeaders.replayable(serverHttpResponse.getHeaders());
                if (headers.getContentType() == null && selectedContentType != null && selectedContentType.isConcrete()) {
                    headers.setContentType(selectedContentType);
                }

                if (body instanceof String && StringHttpMessageConverter.class.isAssignableFrom(selectedConverterType)) {
                    headers.set(IdempotencyHeaders.BODY_FORMAT, IdempotencyHeaders.TEXT_BODY);
                } else if (body instanceof byte[] && ByteArrayHttpMessageConverter.class.isAssignableFrom(selectedConverterType)) {
                    headers.set(IdempotencyHeaders.BODY_FORMAT, IdempotencyHeaders.BINARY_BODY);
                }

                idempotencyService.complete(idempotencyContext, new IdempotencyResponse(
                        status(serverHttpResponse),
                        headers,
                        toJsonCompatibleBody(body)));
                request.removeAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);
            } catch (RuntimeException exception) {
                // Exception handling must not try to complete this record a second time.
                request.removeAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE);
                if (exception instanceof ApiException apiException && body instanceof ErrorResponse) {
                    // An exception handler is already writing this body; throwing here
                    // prevents MVC from resolving a second exception.
                    log.warn("Could not store the idempotent error response | causeType={}",
                            exception.getClass().getName());
                    serverHttpResponse.setStatusCode(apiException.getStatus());
                    final ErrorResponse error = new ErrorResponse().code(apiException.getErrorCode())
                            .message(apiException.getMessage()).timestamp(OffsetDateTime.now());
                    CorrelationContextHolder.get().ifPresent(error::setTraceId);
                    return error;
                }
                throw exception;
            }
        }
        return body;
    }

    private Object toJsonCompatibleBody(final Object body) {
        if (body == null) {
            return null;
        }

        try {
            return objectMapper.readerFor(Object.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(objectMapper.writeValueAsBytes(body));
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot serialize the idempotency response.", exception);
        }
    }

    private int status(final ServerHttpResponse response) {
        if (response instanceof ServletServerHttpResponse servletResponse) {
            return servletResponse.getServletResponse().getStatus();
        }
        return 200;
    }
}
