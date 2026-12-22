package io.labs64.paymentgateway.idempotency;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.time.OffsetDateTime;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.labs64.authcontext.core.AuthContext;
import io.labs64.authcontext.core.AuthContextHolder;
import io.labs64.authcontext.authorization.RequireScopes;
import io.labs64.authcontext.authorization.RequireScopesInterceptor;
import io.labs64.authcontext.authorization.RequireTenant;
import io.labs64.authcontext.authorization.RequireTenantInterceptor;
import io.labs64.paymentgateway.exception.GlobalExceptionHandler;
import io.labs64.paymentgateway.exception.IdempotencyStoreUnavailableException;
import io.labs64.paymentgateway.exception.PaymentInProgressException;
import io.labs64.paymentgateway.exception.PaymentOutcomeUnknownException;
import io.labs64.paymentgateway.exception.PreExecutionValidationException;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.config.IdempotencyWebConfig;
import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.message.ProviderExecutionMessages;
import io.labs64.paymentgateway.message.ValidationMessages;
import io.labs64.paymentgateway.service.IdempotencyService;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.validation.annotation.Validated;
import org.springframework.validation.beanvalidation.MethodValidationPostProcessor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class IdempotencyMvcTest {

    private final IdempotencyService service = mock(IdempotencyService.class);
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @AfterEach
    void clearContext() {
        AuthContextHolder.clear();
        CorrelationContextHolder.clear();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void methodValidationOccursBeforeExecutionIsMarked() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(IdempotencyService.class, () -> service);
            context.registerBean(IdempotencyInterceptor.class, () -> new IdempotencyInterceptor(service, objectMapper));
            context.registerBean(jakarta.validation.Validator.class,
                    () -> Validation.buildDefaultValidatorFactory().getValidator());
            context.registerBean(IdempotencyExecutionAspect.class);
            context.registerBean(ExampleController.class);
            context.registerBean(MethodValidationPostProcessor.class, () -> {
                final var validation = new MethodValidationPostProcessor();
                validation.setValidator(Validation.buildDefaultValidatorFactory().getValidator());
                return validation;
            });
            context.register(IdempotencyWebConfig.class);
            context.refresh();
            final ExampleController proxy = context.getBean(ExampleController.class);
            final org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setAttribute(IdempotencyInterceptor.REQUEST_CONTEXT_ATTRIBUTE,
                    new IdempotencyContext("tenant", "key", "hash", "owner", new IdempotencyOperation("POST", "/example")));
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

            assertThatThrownBy(() -> proxy.validatedParameter("x")).isInstanceOf(ConstraintViolationException.class);
            verify(service, never()).beginExecution(any());
            proxy.validatedParameter("valid");
            verify(service).beginExecution(any());
        }
    }

    @Test
    void invalidBodyReleasesReservationAndCorrectedRequestCanStart() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        final MockMvc mvc = mvc();

        mvc.perform(post("/example").header("Idempotency-Key", "same-key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"\"}"))
                .andExpect(status().isBadRequest());

        verify(service).release(any());
        verify(service, never()).beginExecution(any());

        mvc.perform(post("/example").header("Idempotency-Key", "same-key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"ok\"}"))
                .andExpect(status().isOk());

        verify(service).beginExecution(any());
        verify(service).complete(any(), any());
    }

    @Test
    void errorAfterExecutionIsStoredForReplay() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"fail\"}"))
                .andExpect(status().isInternalServerError());

        final ArgumentCaptor<IdempotencyResponse> response = ArgumentCaptor.forClass(IdempotencyResponse.class);
        verify(service).complete(any(), response.capture());
        assertThat(response.getValue().status()).isEqualTo(500);
        verify(service, never()).release(any());
    }

    @Test
    void unavailableStoreRejectsRequestBeforeExecution() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenThrow(new IdempotencyStoreUnavailableException("unavailable", new RuntimeException()));

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"ok\"}"))
                .andExpect(status().isServiceUnavailable());

        verify(service, never()).beginExecution(any());
        verify(service, never()).complete(any(), any());
    }

    @Test
    void unavailableStoreAfterExecutionReturnsErrorWithoutRepeatingCompletion() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        doThrow(new IdempotencyStoreUnavailableException("unavailable", new RuntimeException()))
                .when(service).complete(any(), any());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"ok\"}"))
                .andExpect(status().isServiceUnavailable());

        verify(service).beginExecution(any());
        verify(service).complete(any(), any());
        verify(service, never()).release(any());
    }

    @Test
    void unavailableStoreWhileWritingAnExceptionReturnsServiceUnavailable() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        CorrelationContextHolder.set("trace-123");
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        doThrow(new IdempotencyStoreUnavailableException("unavailable", new RuntimeException()))
                .when(service).complete(any(), any());

        final String body = mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"fail\"}"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(objectMapper.readTree(body).path("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(objectMapper.readTree(body).path("traceId").asText()).isEqualTo("trace-123");
        verify(service).complete(any(), any());
        verify(service, never()).release(any());
    }

    @Test
    void releaseFailureDoesNotReplaceValidationResponse() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        doThrow(new IdempotencyStoreUnavailableException("unavailable", new RuntimeException()))
                .when(service).release(any());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"\"}"))
                .andExpect(status().isBadRequest());

        verify(service).release(any());
        verify(service, never()).beginExecution(any());
    }

    @Test
    void providerPreparationValidationDoesNotCacheAResponse() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"invalid-checkout\"}"))
                .andExpect(status().isBadRequest());

        verify(service).beginExecution(any());
        verify(service).release(any());
        verify(service, never()).complete(any(), any());
    }

    @Test
    void conflictBeforeProviderExecutionReleasesReservation() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"in-progress\"}"))
                .andExpect(status().isConflict());

        verify(service).release(any());
        verify(service, never()).complete(any(), any());
    }

    @Test
    void conflictAfterProviderExecutionIsStored() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());

        mvc().perform(post("/example").header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"unknown\"}"))
                .andExpect(status().isConflict());

        verify(service).complete(any(), any());
        verify(service, never()).release(any());
    }

    @Test
    void noContentResponseCompletesTheIdempotencyRecord() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        final AtomicReference<IdempotencyResponse> stored = new AtomicReference<>();
        when(service.startOrReplay(any())).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        doAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return null;
        }).when(service).complete(any(), any());

        final MockMvc mvc = mvc();
        mvc.perform(post("/no-content").header("Idempotency-Key", "key"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/no-content").header("Idempotency-Key", "key"))
                .andExpect(status().isNoContent());

        final ArgumentCaptor<IdempotencyResponse> response = ArgumentCaptor.forClass(IdempotencyResponse.class);
        verify(service).complete(any(), response.capture());
        assertThat(response.getValue().status()).isEqualTo(204);
        assertThat(response.getValue().body()).isNull();
        verify(service).beginExecution(any());
    }

    @Test
    void noContentStoreFailureReturnsErrorBeforeResponseIsCommitted() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        doThrow(new IdempotencyStoreUnavailableException("unavailable", new RuntimeException()))
                .when(service).complete(any(), any());

        mvc().perform(post("/no-content").header("Idempotency-Key", "key"))
                .andExpect(status().isServiceUnavailable());

        verify(service).complete(any(), any());
    }

    @Test
    void interfaceAnnotatedOperationMarksExecution() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.empty());
        mvc().perform(post("/interface").header("Idempotency-Key", "key"))
                .andExpect(status().isOk());
        verify(service).beginExecution(any());
        verify(service).complete(any(), any());
    }

    @Test
    void authorizationDenialCannotReplayCachedResponseOrReserveKey() throws Exception {
        AuthContextHolder.set(new AuthContext("unauthorized", "tenant-a", Set.of(), "request-id"));
        when(service.startOrReplay(any())).thenReturn(Optional.of(new IdempotencyResponse(
                200, new org.springframework.http.HttpHeaders(), Map.of("secret", "cached"))));

        mvc(true).perform(post("/protected").header("Idempotency-Key", "key"))
                .andExpect(status().isForbidden());

        verify(service, never()).startOrReplay(any());
    }

    @Test
    void replayMatchesOriginalComplexJson() throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        final AtomicReference<IdempotencyResponse> stored = new AtomicReference<>();
        when(service.startOrReplay(any())).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        doAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return null;
        }).when(service).complete(any(), any());
        final MockMvc mvc = mvc();
        final String first = mvc.perform(post("/complex").header("Idempotency-Key", "same"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        final String replay = mvc.perform(post("/complex").header("Idempotency-Key", "same"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(replay)).isEqualTo(objectMapper.readTree(first));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/text", "/binary"})
    void replayPreservesTextAndBinaryResponseBytes(final String path) throws Exception {
        AuthContextHolder.set(new AuthContext("user", "tenant-a", Set.of(), "request-id"));
        final AtomicReference<IdempotencyResponse> stored = new AtomicReference<>();
        when(service.startOrReplay(any())).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        doAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return null;
        }).when(service).complete(any(), any());
        final MockMvc mvc = mvc();

        final var first = mvc.perform(post(path).header("Idempotency-Key", "same"))
                .andExpect(status().isOk()).andReturn().getResponse();
        final var replay = mvc.perform(post(path).header("Idempotency-Key", "same"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(replay.getContentAsByteArray()).isEqualTo(first.getContentAsByteArray());
        assertThat(replay.getContentType()).isEqualTo(first.getContentType());
        assertThat(replay.getHeader(IdempotencyHeaders.BODY_FORMAT)).isNull();
        verify(service).beginExecution(any());
    }

    private MockMvc mvc() {
        return mvc(false);
    }

    private MockMvc mvc(final boolean authorize) {
        final AspectJProxyFactory factory = new AspectJProxyFactory(new ExampleController());
        factory.setProxyTargetClass(true);
        factory.addAspect(new IdempotencyExecutionAspect(service, Validation.buildDefaultValidatorFactory().getValidator()));
        final var builder = MockMvcBuilders.standaloneSetup((Object) factory.getProxy())
                .addFilters(new IdempotencyRequestBodyCachingFilter());
        if (authorize) {
            builder.addInterceptors(new RequireTenantInterceptor(), new RequireScopesInterceptor());
        }
        return builder.addInterceptors(new IdempotencyInterceptor(service, objectMapper))
                .setControllerAdvice(new IdempotencyResponseBodyAdvice(service, objectMapper),
                        new GlobalExceptionHandler(mock(ValidationMessages.class), mock(ProviderExecutionMessages.class)))
                .build();
    }

    @RestController
    @Validated
    static class ExampleController implements InterfaceEndpoint {
        @PostMapping("/example")
        @IdempotentOperation
        public Map<String, String> create(@Valid @RequestBody final ExampleRequest request) {
            if ("fail".equals(request.value())) {
                throw new IllegalStateException("simulated failure");
            }
            if ("in-progress".equals(request.value())) {
                throw new PaymentInProgressException("busy");
            }
            if ("unknown".equals(request.value())) {
                throw new PaymentOutcomeUnknownException("unknown");
            }
            if ("invalid-checkout".equals(request.value())) {
                throw new PreExecutionValidationException(new ProviderValidationException("invalid checkout"));
            }
            return Map.of("value", request.value());
        }

        @IdempotentOperation
        public void validatedParameter(@Size(min = 3) final String value) { }

        @PostMapping("/no-content")
        @IdempotentOperation
        public ResponseEntity<Void> noContent() {
            return ResponseEntity.noContent().build();
        }

        @PostMapping("/protected")
        @IdempotentOperation
        @RequireTenant
        @RequireScopes("payment:pay")
        public Map<String, String> protectedOperation() {
            return Map.of("result", "ok");
        }

        @PostMapping("/complex")
        @IdempotentOperation
        public Map<String, Object> complex() {
            return Map.of("time", OffsetDateTime.parse("2026-12-17T10:00:00Z"),
                    "amount", new BigDecimal("1.20"), "nested", Map.of("quantity", 2));
        }

        @PostMapping("/text")
        @IdempotentOperation
        public ResponseEntity<String> text() {
            return ResponseEntity.ok().contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
                    .body("Захищено ✓");
        }

        @PostMapping("/binary")
        @IdempotentOperation
        public ResponseEntity<byte[]> binary() {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new byte[] {0, 1, 42, (byte) 255});
        }

        @Override
        public Map<String, String> interfaceOperation() {
            return Map.of("result", "ok");
        }
    }

    interface InterfaceEndpoint {
        @PostMapping("/interface")
        @IdempotentOperation
        Map<String, String> interfaceOperation();
    }

    record ExampleRequest(@NotBlank String value) { }
}
