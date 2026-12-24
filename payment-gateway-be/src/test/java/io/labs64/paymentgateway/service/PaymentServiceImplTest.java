package io.labs64.paymentgateway.service;

import io.labs64.paymentgateway.testsupport.LogCapture;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.labs64.paymentgateway.config.PaymentGatewayProperties.PaymentDefinition;
import io.labs64.paymentgateway.correlation.CorrelationEntityType;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.psp.spi.PaymentContext;
import io.labs64.paymentgateway.psp.spi.PaymentExecutionRequest;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.service.filter.PaymentFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentServiceImplTest {

    private static final String TENANT_ID = "tenant-a";
    private static final String PROVIDER = "stripe";
    private static final UUID PAYMENT_PROVIDER_ID = UUID.fromString("550e8400-e29b-41d4-a716-446655440010");

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private CorrelationTraceService correlationTraceService;

    @Mock
    private PaymentProviderService paymentProviderService;

    @Mock
    private PaymentDefinitionService paymentDefinitionService;

    @Mock
    private PaymentExecutionService executionService;

    @Mock
    private PaymentEventPublisher paymentEventPublisher;

    @Mock
    private PaymentMessages msg;

    @Mock
    private PaymentProvider provider;

    @InjectMocks
    private PaymentServiceImpl service;

    @Test
    void listPassesNullStatusWhenFilterIsNull() {
        when(paymentRepository.searchByTenantId(TENANT_ID, null, Pageable.unpaged()))
                .thenReturn(new PageImpl<>(List.of(payment())));

        assertThat(service.list(TENANT_ID, null, Pageable.unpaged()).getContent()).hasSize(1);

        verify(paymentRepository).searchByTenantId(TENANT_ID, null, Pageable.unpaged());
    }

    @Test
    void listPassesStatusFromFilter() {
        when(paymentRepository.searchByTenantId(TENANT_ID, PaymentStatus.READY, Pageable.unpaged()))
                .thenReturn(new PageImpl<>(List.of(payment())));

        service.list(TENANT_ID, new PaymentFilter(PaymentStatus.READY), Pageable.unpaged());

        verify(paymentRepository).searchByTenantId(TENANT_ID, PaymentStatus.READY, Pageable.unpaged());
    }

    @Test
    void createAssignsTenantPaymentProviderAndReadyStatus() {
        final PaymentEntity input = PaymentEntity.builder()
                .id(UUID.randomUUID())
                .purchaseOrder(Map.of("grossAmount", 3000L))
                .build();
        final PaymentProviderEntity paymentProvider = paymentProvider(true);
        when(paymentProviderService.getForUpdate(TENANT_ID, PAYMENT_PROVIDER_ID)).thenReturn(paymentProvider);
        when(paymentRepository.save(input)).thenReturn(input);

        final PaymentEntity result = service.create(TENANT_ID, PAYMENT_PROVIDER_ID, input);

        assertThat(result.getTenantId()).isEqualTo(TENANT_ID);
        assertThat(result.getPaymentProvider()).isSameAs(paymentProvider);
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.READY);
        verify(paymentRepository).save(input);
        verify(correlationTraceService).attach(CorrelationEntityType.PAYMENT, input.getId());
        verify(paymentEventPublisher).publishCreated(input);
    }

    @Test
    void createRejectsInactivePaymentProvider() {
        when(paymentProviderService.getForUpdate(TENANT_ID, PAYMENT_PROVIDER_ID)).thenReturn(paymentProvider(false));
        when(msg.inactivePaymentProvider(PROVIDER)).thenReturn("inactive");

        assertThatThrownBy(() -> service.create(TENANT_ID, PAYMENT_PROVIDER_ID, payment()))
                .isInstanceOf(ConflictException.class);

        verify(paymentRepository, never()).save(any());
    }

    @Test
    void createRejectsRecurringPaymentWhenDefinitionDisallowsIt() {
        final PaymentEntity input = payment();
        input.setRecurrence(Map.of("type", "DURATION", "expression", "P1M", "timezone", "UTC"));
        final PaymentProviderEntity paymentProvider = paymentProvider(true);
        when(paymentProviderService.getForUpdate(TENANT_ID, PAYMENT_PROVIDER_ID)).thenReturn(paymentProvider);
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(msg.recurringNotAllowed(PROVIDER)).thenReturn("recurring not allowed");

        assertThatThrownBy(() -> service.create(TENANT_ID, PAYMENT_PROVIDER_ID, input))
                .isInstanceOf(ConflictException.class)
                .hasMessage("recurring not allowed");

        verify(paymentRepository, never()).save(any());
    }

    @Test
    void updateRejectsRecurringPaymentWhenDefinitionDisallowsIt() {
        final PaymentEntity payment = payment();
        when(paymentRepository.findByIdAndTenantId(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(msg.recurringNotAllowed(PROVIDER)).thenReturn("recurring not allowed");

        assertThatThrownBy(() -> service.update(
                TENANT_ID, payment.getId(),
                p -> p.setRecurrence(Map.of("type", "DURATION", "expression", "P1M", "timezone", "UTC"))))
                .isInstanceOf(ConflictException.class)
                .hasMessage("recurring not allowed");
    }

    @Test
    void updateRejectsClosedPayment() {
        final PaymentEntity payment = payment();
        payment.setStatus(PaymentStatus.CLOSED);
        when(paymentRepository.findByIdAndTenantId(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(msg.cannotUpdateClosed(payment.getId())).thenReturn("closed");

        assertThatThrownBy(() -> service.update(TENANT_ID, payment.getId(), p -> p.setStatus(PaymentStatus.READY)))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void closeSetsClosedStatusAndPublishesClosedEvent() {
        final PaymentEntity payment = payment();
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));

        final PaymentEntity result = service.close(TENANT_ID, payment.getId());

        assertThat(result.getStatus()).isEqualTo(PaymentStatus.CLOSED);
        verify(paymentEventPublisher).publishClosed(payment, null);
    }

    @Test
    void payDelegatesPreparationAndCompletionAroundProviderCall() {
        final UUID paymentId = UUID.randomUUID();
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, paymentId, UUID.randomUUID(), 0L, UUID.randomUUID(), provider, context);
        final PaymentResult result = new PaymentResult(PROVIDER,
                PaymentTransactionStatus.PENDING, Map.of(), null, null);
        final PayPaymentResponse expected = new PayPaymentResponse(payment(), null, null);
        when(executionService.prepare(TENANT_ID, paymentId, PaymentExecutionRequest.empty())).thenReturn(attempt);
        when(provider.execute(context)).thenReturn(result);
        when(executionService.complete(attempt, result)).thenReturn(expected);

        assertThat(service.pay(TENANT_ID, paymentId)).isSameAs(expected);

        final InOrder order = Mockito.inOrder(executionService, provider);
        order.verify(executionService).prepare(TENANT_ID, paymentId, PaymentExecutionRequest.empty());
        order.verify(provider).execute(context);
        order.verify(executionService).complete(attempt, result);
        verify(executionService, never()).recordFailure(any(), any());
    }

    @Test
    void payDelegatesTechnicalFailureWithoutCompletingAttempt() {
        final UUID paymentId = UUID.randomUUID();
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, paymentId, UUID.randomUUID(), 0L, UUID.randomUUID(), provider, context);
        final PayPaymentResponse expected = new PayPaymentResponse(payment(), null, null);
        when(executionService.prepare(TENANT_ID, paymentId, PaymentExecutionRequest.empty())).thenReturn(attempt);
        when(provider.execute(context)).thenThrow(new ProviderExecutionException(
                ProviderExecutionFailure.UNAVAILABLE, "secret-value", new IllegalArgumentException("billing@example.com")));
        when(executionService.recordFailure(attempt, ProviderExecutionFailure.UNAVAILABLE)).thenReturn(expected);

        try (LogCapture logs = new LogCapture(PaymentServiceImpl.class)) {
            assertThat(service.pay(TENANT_ID, paymentId, null)).isSameAs(expected);
            assertThat(logs.output()).contains("UNAVAILABLE").doesNotContain("secret-value", "billing@example.com");
        }

        verify(executionService).recordFailure(attempt, ProviderExecutionFailure.UNAVAILABLE);
        verify(executionService, never()).complete(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unexpectedAdapterFailureReleasesOwnLeaseAndPreservesOriginalError(final boolean cleanupFails) {
        final UUID paymentId = UUID.randomUUID();
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, paymentId, UUID.randomUUID(), 0L, UUID.randomUUID(), provider, context);
        final IllegalStateException original = new IllegalStateException("Unexpected adapter failure");
        final IllegalStateException cleanupFailure = new IllegalStateException("Database unavailable");
        when(executionService.prepare(TENANT_ID, paymentId, PaymentExecutionRequest.empty())).thenReturn(attempt);
        when(provider.execute(context)).thenThrow(original);
        if (cleanupFails) {
            Mockito.doThrow(cleanupFailure).when(executionService).releaseExecution(attempt);
        }

        assertThatThrownBy(() -> service.pay(TENANT_ID, paymentId)).isSameAs(original);

        verify(executionService).releaseExecution(attempt);
        verify(executionService, never()).recordFailure(any(), any());
        verify(executionService, never()).complete(any(), any());
        assertThat(original.getSuppressed()).containsExactly(cleanupFails ? new Throwable[]{cleanupFailure} : new Throwable[]{});
    }

    private static PaymentEntity payment() {
        return PaymentEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .paymentProvider(paymentProvider(true))
                .status(PaymentStatus.READY)
                .purchaseOrder(Map.of("grossAmount", 3000L, "currency", "USD"))
                .build();
    }

    private static PaymentProviderEntity paymentProvider(final boolean active) {
        return PaymentProviderEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .provider(PROVIDER)
                .active(active)
                .build();
    }

    private static PaymentDefinition definition() {
        final PaymentDefinition definition = new PaymentDefinition();
        definition.setProvider(PROVIDER);
        definition.setEnabled(true);
        return definition;
    }
}
