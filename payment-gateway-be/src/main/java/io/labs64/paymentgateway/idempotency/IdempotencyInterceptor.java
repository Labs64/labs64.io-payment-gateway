package io.labs64.paymentgateway.idempotency;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.labs64.paymentgateway.exception.TenantRequiredException;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.exception.UnsupportedIdempotencyContentTypeException;
import io.labs64.paymentgateway.service.IdempotencyService;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.core.ResolvableType;
import org.springframework.util.ClassUtils;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.WebUtils;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import io.labs64.authcontext.core.AuthContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.ServletResponse;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class IdempotencyInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyInterceptor.class);

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String REQUEST_CONTEXT_ATTRIBUTE = IdempotencyInterceptor.class.getName() + ".context";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod handlerMethod)
                || !handlerMethod.hasMethodAnnotation(IdempotentOperation.class)) {
            return true;
        }

        final String idempotencyKey = request.getHeader(IDEMPOTENCY_KEY_HEADER);
        if (idempotencyKey == null) {
            return true;
        }

        if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH
                || Collections.list(request.getHeaders(IDEMPOTENCY_KEY_HEADER)).size() != 1) {
            throw new ValidationException("Idempotency-Key must be a single non-blank value of at most "
                    + MAX_IDEMPOTENCY_KEY_LENGTH + " characters.");
        }

        if (request.getContentType() != null) {
            final MediaType contentType;
            try {
                contentType = MediaType.parseMediaType(request.getContentType());
            } catch (org.springframework.http.InvalidMediaTypeException exception) {
                throw new ValidationException("Invalid Content-Type header.");
            }
            if ("multipart".equalsIgnoreCase(contentType.getType())
                    || MediaType.APPLICATION_FORM_URLENCODED.isCompatibleWith(contentType)) {
                throw new UnsupportedIdempotencyContentTypeException();
            }
        }

        // A final method cannot be intercepted by the execution aspect. Reject it
        // before reserving a key rather than silently executing without protection.
        final Method method = ClassUtils.getMostSpecificMethod(handlerMethod.getMethod(), handlerMethod.getBeanType());
        if (Modifier.isFinal(method.getModifiers())) {
            throw new IllegalStateException("Idempotent controller methods must not be final.");
        }

        // The execution aspect's within() pointcut matches methods declared on
        // controller classes, not inherited methods from unannotated base types.
        final Class<?> declaringClass = method.getDeclaringClass();
        if (!declaringClass.isAnnotationPresent(RestController.class)
                && !declaringClass.isAnnotationPresent(Controller.class)) {
            throw new IllegalStateException("Idempotent methods must be declared on a controller class.");
        }

        final Class<?> bodyType = ResponseEntity.class.isAssignableFrom(method.getReturnType())
                ? ResolvableType.forMethodReturnType(method, handlerMethod.getBeanType()).getGeneric(0).resolve()
                : method.getReturnType();
        if (Arrays.stream(method.getParameterTypes()).anyMatch(ServletResponse.class::isAssignableFrom)
                || (bodyType != null && (StreamingResponseBody.class.isAssignableFrom(bodyType)
                || ResponseBodyEmitter.class.isAssignableFrom(bodyType)
                || Resource.class.isAssignableFrom(bodyType)
                || java.io.InputStream.class.isAssignableFrom(bodyType)))) {
            throw new IllegalStateException("Streaming or direct servlet responses cannot be idempotent.");
        }

        final IdempotencyContext context = new IdempotencyContext(
                requireTenantId(),
                idempotencyKey,
                requestHash(request),
                UUID.randomUUID().toString(),
                new IdempotencyOperation(request.getMethod(), pathPattern(request)));

        final Optional<IdempotencyResponse> cachedResponse = idempotencyService.startOrReplay(context);
        if (cachedResponse.isEmpty()) {
            request.setAttribute(REQUEST_CONTEXT_ATTRIBUTE, context);
            return true;
        }

        final Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        log.info("Idempotent replay | method={}, route={}, tenantId={}, status={}",
                request.getMethod(), route instanceof String pattern && !pattern.isBlank() ? pattern : "unknown",
                context.tenantId(), cachedResponse.get().status());
        writeCachedResponse(response, cachedResponse.get());
        return false;
    }

    @Override
    public void afterCompletion(final HttpServletRequest request, final HttpServletResponse response,
            final Object handler, final Exception exception) {
        final Object context = request.getAttribute(REQUEST_CONTEXT_ATTRIBUTE);
        if (!(context instanceof IdempotencyContext idempotencyContext)) {
            return;
        }
        request.removeAttribute(REQUEST_CONTEXT_ATTRIBUTE);
        try {
            if (!Boolean.TRUE.equals(request.getAttribute(IdempotencyExecutionAspect.EXECUTING_ATTRIBUTE))
                    || Boolean.TRUE.equals(request.getAttribute(IdempotencyResponseBodyAdvice.RELEASE_IDEMPOTENCY_RECORD_ATTRIBUTE))) {
                idempotencyService.release(idempotencyContext);
            } else if (exception == null && (response.getStatus() == HttpServletResponse.SC_NO_CONTENT
                    || returnsNoBody(handler))) {
                // MVC does not invoke ResponseBodyAdvice for some bodyless results.
                final HttpHeaders headers = new HttpHeaders();
                response.getHeaderNames().forEach(name -> headers.put(name, List.copyOf(response.getHeaders(name))));
                idempotencyService.complete(idempotencyContext,
                        new IdempotencyResponse(response.getStatus(), IdempotencyHeaders.replayable(headers), null));
            }
        } catch (RuntimeException cleanupFailure) {
            log.warn("Could not finish idempotency bookkeeping after request completion | causeType={}",
                    cleanupFailure.getClass().getName());
        }
    }

    private boolean returnsNoBody(final Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return false;
        }
        final Class<?> returnType = method.getMethod().getReturnType();
        if (returnType == void.class) {
            // A void handler receiving the response can write arbitrary body bytes.
            return Arrays.stream(method.getMethod().getParameterTypes())
                    .noneMatch(ServletResponse.class::isAssignableFrom);
        }
        return ResponseEntity.class.isAssignableFrom(returnType)
                && ResolvableType.forMethodReturnType(method.getMethod(), method.getBeanType())
                        .getGeneric(0).resolve() == Void.class;
    }

    private String pathPattern(final HttpServletRequest request) {
        final Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern instanceof String pathPattern && !pathPattern.isBlank()) {
            return pathPattern;
        }
        return request.getRequestURI();
    }

    private void writeCachedResponse(
            final HttpServletResponse response,
            final IdempotencyResponse cachedResponse) throws IOException {
        response.setStatus(cachedResponse.status());
        IdempotencyHeaders.replayable(cachedResponse.headers()).forEach((name, values) -> {
            if (!values.isEmpty()) {
                response.setHeader(name, values.getFirst());
                values.stream().skip(1).forEach(value -> response.addHeader(name, value));
            }
        });

        if (cachedResponse.body() != null) {
            if (response.getContentType() == null) {
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            }
            final String format = cachedResponse.headers().getFirst(IdempotencyHeaders.BODY_FORMAT);
            if (IdempotencyHeaders.TEXT_BODY.equals(format) && cachedResponse.body() instanceof String text) {
                response.getWriter().write(text);
            } else if (IdempotencyHeaders.BINARY_BODY.equals(format) && cachedResponse.body() instanceof String encoded) {
                response.getOutputStream().write(Base64.getDecoder().decode(encoded));
            } else {
                objectMapper.writeValue(response.getOutputStream(), cachedResponse.body());
            }
        }
    }

    private String requestHash(final HttpServletRequest request) throws IOException {
        final MessageDigest digest = sha256();
        update(digest, requireTenantId());
        update(digest, request.getMethod());
        update(digest, request.getRequestURI());
        update(digest, request.getQueryString());
        digest.update(requestBody(request));
        return HexFormat.of().formatHex(digest.digest());
    }

    private MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest is not available.", ex);
        }
    }

    private void update(final MessageDigest digest, final String value) {
        if (value != null) {
            digest.update(value.getBytes(StandardCharsets.UTF_8));
        }
        digest.update((byte) 0);
    }

    private byte[] requestBody(final HttpServletRequest request) throws IOException {
        final CachedBodyHttpServletRequest cachedRequest =
                WebUtils.getNativeRequest(request, CachedBodyHttpServletRequest.class);
        if (cachedRequest != null) {
            cachedRequest.cacheBody();
            return cachedRequest.getCachedBody();
        }
        throw new IllegalStateException("Idempotency request body was not cached.");
    }

    private String requireTenantId() {
        final String tenantId = AuthContextHolder.require().tenantId();

        if (StringUtils.isBlank(tenantId)) {
            throw new TenantRequiredException();
        }

        return tenantId;
    }
}
