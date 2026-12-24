package io.labs64.paymentgateway.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.entity.CheckoutSessionEntity;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.message.PaymentTransactionMessages;
import io.labs64.paymentgateway.message.ProviderExecutionMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.model.StatusDetails;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.repository.DuplicatePaymentSuccessOutboxRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import io.labs64.paymentgateway.service.filter.PaymentTransactionFilter;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentTransactionServiceImplTest {

    private static final String TENANT_ID = "tenant-a";

    @Mock
    private PaymentTransactionRepository repository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentTransactionMessages msg;

    @Mock
    private PaymentMessages paymentMessages;

    @Mock
    private ProviderExecutionMessages providerExecutionMessages;

    @Mock
    private EntityManager entityManager;

    @Mock
    private PaymentEventPublisher paymentEventPublisher;

    @Mock
    private CheckoutSessionService checkoutSessionService;

    @Mock
    private PaymentNextActionService paymentNextActionService;

    @Mock
    private DuplicatePaymentSuccessOutboxRepository duplicatePaymentSuccessOutboxRepository;

    @InjectMocks
    private PaymentTransactionServiceImpl service;

    @BeforeEach
    void stubPaymentLockLookups() {
        lenient().when(repository.findByIdAndTenantId(any(), any())).thenAnswer(invocation ->
                repository.findByIdAndTenantIdForUpdate(invocation.getArgument(0), invocation.getArgument(1)));
        lenient().when(paymentRepository.findByIdAndTenantIdForUpdate(any(), any())).thenAnswer(invocation ->
                Optional.of(PaymentEntity.builder().id(invocation.getArgument(0)).build()));
    }

    @Test
    void findUsesTenantScopedRepositoryLookup() {
        final UUID id = UUID.randomUUID();
        final PaymentTransactionEntity entity = transaction();
        entity.setId(id);
        when(repository.findByIdAndTenantId(id, TENANT_ID)).thenReturn(Optional.of(entity));

        assertThat(service.find(TENANT_ID, id)).containsSame(entity);
    }

    @Test
    void getThrowsNotFoundWhenTenantScopedLookupIsEmpty() {
        final UUID id = UUID.randomUUID();
        when(repository.findByIdAndTenantId(id, TENANT_ID)).thenReturn(Optional.empty());
        when(msg.notFound(id)).thenReturn("not found");

        assertThatThrownBy(() -> service.get(TENANT_ID, id))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void listPassesNullFiltersWhenFilterIsNull() {
        when(repository.searchByTenantId(TENANT_ID, null, null, Pageable.unpaged()))
                .thenReturn(new PageImpl<>(List.of(transaction())));

        assertThat(service.list(TENANT_ID, null, Pageable.unpaged()).getContent()).hasSize(1);

        verify(repository).searchByTenantId(TENANT_ID, null, null, Pageable.unpaged());
    }

    @Test
    void listPassesPaymentIdAndStatusFilters() {
        final UUID paymentId = UUID.randomUUID();
        final PaymentTransactionFilter filter = new PaymentTransactionFilter(paymentId, PaymentTransactionStatus.SUCCESS);
        when(repository.searchByTenantId(TENANT_ID, paymentId, PaymentTransactionStatus.SUCCESS, Pageable.unpaged()))
                .thenReturn(new PageImpl<>(List.of(transaction())));

        service.list(TENANT_ID, filter, Pageable.unpaged());

        verify(repository).searchByTenantId(TENANT_ID, paymentId, PaymentTransactionStatus.SUCCESS, Pageable.unpaged());
    }

    @Test
    void createRejectsNullEntity() {
        when(msg.required()).thenReturn("required");

        assertThatThrownBy(() -> service.create(TENANT_ID, null))
                .isInstanceOf(ValidationException.class);

        verify(repository, never()).save(any());
    }

    @Test
    void createRejectsMissingPayment() {
        final PaymentTransactionEntity entity = transaction();
        entity.setPayment(null);
        when(msg.paymentRequired()).thenReturn("payment required");

        assertThatThrownBy(() -> service.create(TENANT_ID, entity))
                .isInstanceOf(ValidationException.class);

        verify(repository, never()).save(any());
    }

    @Test
    void createAssignsTenantAndPersistsTransaction() {
        final PaymentTransactionEntity entity = transaction();
        when(repository.save(entity)).thenReturn(entity);

        final PaymentTransactionEntity result = service.create(TENANT_ID, entity);

        assertThat(result.getTenantId()).isEqualTo(TENANT_ID);
        verify(repository).save(entity);
    }

    @Test
    void updateAppliesUpdaterToTenantScopedTransaction() {
        final UUID id = UUID.randomUUID();
        final PaymentTransactionEntity entity = transaction();
        entity.setId(id);
        entity.setStatus(PaymentTransactionStatus.PENDING);
        when(repository.findByIdAndTenantId(id, TENANT_ID)).thenReturn(Optional.of(entity));

        final PaymentTransactionEntity result = service.update(
                TENANT_ID,
                id,
                pt -> pt.setStatus(PaymentTransactionStatus.SUCCESS));

        assertThat(result.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
    }

    @Test
    void updateThrowsNotFoundWhenTransactionDoesNotExistForTenant() {
        final UUID id = UUID.randomUUID();
        when(repository.findByIdAndTenantId(id, TENANT_ID)).thenReturn(Optional.empty());
        when(msg.notFound(id)).thenReturn("not found");

        assertThatThrownBy(() -> service.update(TENANT_ID, id, pt -> pt.setStatus(PaymentTransactionStatus.SUCCESS)))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void updateIfNonTerminalAppliesUpdaterToLockedTransaction() {
        final UUID id = UUID.randomUUID();
        final PaymentTransactionEntity entity = transaction();
        entity.setId(id);
        when(repository.findByIdAndTenantIdForUpdate(id, TENANT_ID)).thenReturn(Optional.of(entity));

        final PaymentTransactionEntity result = service.updateIfNonTerminal(
                TENANT_ID,
                id,
                pt -> pt.setStatus(PaymentTransactionStatus.SUCCESS));

        assertThat(result.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        verify(entityManager).refresh(entity);
    }

    @Test
    void updateIfNonTerminalDoesNotInvokeUpdaterForTerminalTransaction() {
        final UUID id = UUID.randomUUID();
        final PaymentTransactionEntity entity = transaction();
        entity.setId(id);
        entity.setStatus(PaymentTransactionStatus.SUCCESS);
        @SuppressWarnings("unchecked")
        final Consumer<PaymentTransactionEntity> updater = Mockito.mock(Consumer.class);
        when(repository.findByIdAndTenantIdForUpdate(id, TENANT_ID)).thenReturn(Optional.of(entity));

        final PaymentTransactionEntity result = service.updateIfNonTerminal(TENANT_ID, id, updater);

        assertThat(result).isSameAs(entity);
        verify(updater, never()).accept(any());
    }

    @Test
    void updateIfNonTerminalThrowsNotFoundWhenTransactionDoesNotExistForTenant() {
        final UUID id = UUID.randomUUID();
        when(repository.findByIdAndTenantIdForUpdate(id, TENANT_ID)).thenReturn(Optional.empty());
        when(msg.notFound(id)).thenReturn("not found");

        assertThatThrownBy(() -> service.updateIfNonTerminal(
                TENANT_ID,
                id,
                pt -> pt.setStatus(PaymentTransactionStatus.SUCCESS)))
                .isInstanceOf(NotFoundException.class);
    }

    @ParameterizedTest
    @EnumSource(ProviderExecutionFailure.class)
    void recordProviderExecutionFailureKeepsTransactionPendingWithLocalizedDetails(
            final ProviderExecutionFailure failure) {
        final PaymentTransactionEntity transaction = transaction();
        final String expectedCode = switch (failure) {
            case UNAVAILABLE -> "PROVIDER_UNAVAILABLE";
            case AUTHENTICATION_FAILED -> "PROVIDER_AUTHENTICATION_FAILED";
            case INVALID_RESPONSE -> "PROVIDER_RESPONSE_INVALID";
            case RECONCILIATION_REQUIRED -> "RECONCILIATION_REQUIRED";
        };
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));
        when(providerExecutionMessages.message(failure)).thenReturn("Localized provider message.");

        final PaymentTransactionEntity updated =
                service.recordProviderExecutionFailure(transaction, failure);

        assertThat(updated.getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        assertThat(updated.getStatusDetails()).isEqualTo(
                new StatusDetails().code(expectedCode).message("Localized provider message."));
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
    }

    @Test
    void applyResultClosesOneTimePaymentAndPublishesLifecycleEvents() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentResult result = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        final PaymentTransactionEntity updated = service.applyResult(transaction, result);

        assertThat(updated.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        assertThat(updated.getStatusDetails()).isEqualTo(new StatusDetails().code("SUCCESS").message("Provider result"));
        assertThat(updated.getPspData()).containsEntry("providerReference", "reference");
        assertThat(updated.getPayment().getStatus()).isEqualTo(PaymentStatus.CLOSED);
        verify(paymentEventPublisher).publishFinalized(updated.getPayment(), updated);
        verify(paymentEventPublisher).publishClosed(updated.getPayment(), updated);
    }

    @Test
    void applyResultKeepsRecurringPaymentReadyAfterSuccess() {
        final PaymentTransactionEntity transaction = transaction();
        transaction.getPayment().setRecurrence(Map.of("interval", "MONTH"));
        final PaymentResult result = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyResult(transaction, result);

        assertThat(transaction.getPayment().getStatus()).isEqualTo(PaymentStatus.READY);
        verify(paymentEventPublisher).publishFinalized(transaction.getPayment(), transaction);
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
        verify(duplicatePaymentSuccessOutboxRepository, never()).recordDuplicateSuccess(any(), any(), any(), nullable(String.class));
    }

    @Test
    void applyResultFinalizesFailureWithoutChangingPaymentStatus() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentResult result = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.FAILED);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyResult(transaction, result);

        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.FAILED);
        assertThat(transaction.getPayment().getStatus()).isEqualTo(PaymentStatus.READY);
        verify(paymentEventPublisher).publishFinalized(transaction.getPayment(), transaction);
        verify(paymentNextActionService).deleteByTransactionId(transaction.getId());
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
        verify(duplicatePaymentSuccessOutboxRepository, never()).recordDuplicateSuccess(any(), any(), any(), nullable(String.class));
    }

    @Test
    void applyResultIgnoresResultForTerminalTransaction() {
        final PaymentTransactionEntity transaction = transaction();
        transaction.setStatus(PaymentTransactionStatus.SUCCESS);
        final PaymentResult result = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.FAILED);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyResult(transaction, result);

        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
    }

    @Test
    void confirmedSuccessCorrectsFailedAttemptAndIsIdempotent() {
        final PaymentTransactionEntity transaction = transaction();
        transaction.setStatus(PaymentTransactionStatus.FAILED);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));
        final PaymentResult success = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS);

        service.applyResult(transaction, success);
        service.applyResult(transaction, success);

        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        assertThat(transaction.getPayment().getStatus()).isEqualTo(PaymentStatus.CLOSED);
        verify(paymentEventPublisher).publishFinalized(transaction.getPayment(), transaction);
        verify(paymentEventPublisher).publishClosed(transaction.getPayment(), transaction);
        verify(duplicatePaymentSuccessOutboxRepository).recordDuplicateSuccess(eq(TENANT_ID), eq(transaction.getPayment().getId()), eq(transaction.getId()), nullable(String.class));
    }

    @Test
    void passesCurrentCorrelationIdToDuplicateSuccessOutbox() {
        final PaymentTransactionEntity transaction = transaction();
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        CorrelationContextHolder.set("request-123");
        try {
            service.applyResult(transaction, result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS));
        } finally {
            CorrelationContextHolder.clear();
        }

        verify(duplicatePaymentSuccessOutboxRepository).recordDuplicateSuccess(
                TENANT_ID, transaction.getPayment().getId(), transaction.getId(), "request-123");
    }

    @Test
    void lateSuccessDoesNotCloseAlreadyClosedPaymentAgain() {
        final PaymentTransactionEntity transaction = transaction();
        transaction.setStatus(PaymentTransactionStatus.FAILED);
        transaction.getPayment().setStatus(PaymentStatus.CLOSED);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyResult(transaction, result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS));

        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        verify(paymentEventPublisher).publishFinalized(transaction.getPayment(), transaction);
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
    }

    @Test
    void failedAttemptCannotReturnToPending() {
        final PaymentTransactionEntity transaction = transaction();
        transaction.setStatus(PaymentTransactionStatus.FAILED);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyResult(transaction, result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING));

        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.FAILED);
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void stalePendingExecutionCannotOverwriteNewerProcessingSnapshot() {
        final PaymentTransactionEntity current = transaction();
        current.setVersion(6L);
        current.setStatusDetails(new StatusDetails().code("PROCESSING").message("Capture pending"));
        current.setPspData(Map.of("captureId", "capture-1"));
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        final PaymentResult stale = new PaymentResult("provider",
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of("orderId", "order-1"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("AWAITING_CUSTOMER", "Old redirect"), null);

        final PaymentTransitionOutcome outcome = service.applyExecutionResult(current, stale, 5L);

        assertThat(outcome.applied()).isFalse();
        assertThat(outcome.transaction()).isSameAs(current);
        assertThat(current.getStatusDetails().getCode()).isEqualTo("PROCESSING");
        assertThat(current.getPspData()).containsExactlyEntriesOf(Map.of("captureId", "capture-1"));
        verify(paymentNextActionService, never()).deleteByTransactionId(any());
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void staleTechnicalFailureDoesNotReplaceNewerDetails() {
        final PaymentTransactionEntity current = transaction();
        current.setVersion(6L);
        current.setStatusDetails(new StatusDetails().code("PROCESSING"));
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));

        final PaymentTransitionOutcome outcome = service.recordExecutionFailure(
                current, ProviderExecutionFailure.UNAVAILABLE, 5L);

        assertThat(outcome.applied()).isFalse();
        assertThat(current.getStatusDetails().getCode()).isEqualTo("PROCESSING");
        verify(providerExecutionMessages, never()).message(any());
    }

    @Test
    void acceptedSnapshotReplacesOldErrorsInsteadOfMergingThem() {
        final PaymentTransactionEntity current = transaction();
        current.setPspData(Map.of("error", "old refusal", "status", "FAILED"));
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        final PaymentResult incoming = result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING);

        final PaymentTransitionOutcome outcome = service.applyExecutionResult(current, incoming, 0L);

        assertThat(outcome.applied()).isTrue();
        assertThat(current.getPspData()).isEqualTo(incoming.pspData()).doesNotContainKeys("error", "status");
    }

    @Test
    void processingWebhookClearsOldCustomerActionWithoutSavingBrowserNavigation() {
        final PaymentTransactionEntity current = transaction();
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        final CheckoutSessionEntity session =
                CheckoutSessionEntity.builder()
                        .id(UUID.randomUUID()).tenantId(TENANT_ID).paymentTransactionId(current.getId()).build();
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, current.getId()))
                .thenReturn(Optional.of(session));
        final PaymentWebhookResult result =
                new PaymentWebhookResult("provider",
                        io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                        Map.of("captureId", "capture-1"),
                        new io.labs64.paymentgateway.psp.spi.StatusDetails("PROCESSING", "Capture pending"));

        service.applyResult(current, result);

        assertThat(current.getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        verify(checkoutSessionService).updateNextAction(TENANT_ID, session.getId(), null);
        verify(paymentNextActionService).deleteByTransactionId(current.getId());
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void confirmedSuccessWithChangedVersionUsesCurrentEntityAndClearsBothActionStores() {
        final PaymentTransactionEntity current = transaction();
        current.setVersion(6L);
        current.setStatus(PaymentTransactionStatus.FAILED);
        final PaymentTransactionEntity detached = PaymentTransactionEntity.builder()
                .id(current.getId()).tenantId(TENANT_ID).status(PaymentTransactionStatus.PENDING).version(5L).build();
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        final CheckoutSessionEntity session =
                CheckoutSessionEntity.builder()
                        .id(UUID.randomUUID()).tenantId(TENANT_ID).paymentTransactionId(current.getId()).build();
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, current.getId()))
                .thenReturn(Optional.of(session));

        final PaymentTransitionOutcome outcome = service.applyExecutionResult(
                detached, result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS), 5L);

        assertThat(outcome.applied()).isTrue();
        assertThat(outcome.transaction()).isSameAs(current);
        assertThat(current.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        assertThat(detached.getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        verify(checkoutSessionService).updateNextAction(TENANT_ID, session.getId(), null);
        verify(paymentNextActionService).deleteByTransactionId(current.getId());
    }

    @Test
    void missingParentPaymentUsesPaymentMessageAndPaymentId() {
        final PaymentTransactionEntity transaction = transaction();
        final UUID paymentId = transaction.getPayment().getId();
        when(paymentRepository.findByIdAndTenantIdForUpdate(paymentId, TENANT_ID)).thenReturn(Optional.empty());
        when(paymentMessages.notFound(paymentId)).thenReturn("Payment missing");

        assertThatThrownBy(() -> service.applyResult(transaction,
                result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING)))
                .isInstanceOf(NotFoundException.class).hasMessage("Payment missing");

        verify(msg, never()).notFound(transaction.getId());
    }

    @Test
    void loadedReferenceAvoidsAnotherLookupButKeepsLocksAndRefreshes() {
        final PaymentTransactionEntity transaction = transaction();
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID))
                .thenReturn(Optional.of(transaction));

        service.applyExecutionResult(transaction,
                result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING), 0L);

        verify(repository, never()).findByIdAndTenantId(any(), any());
        final InOrder order = Mockito.inOrder(paymentRepository, repository, entityManager);
        order.verify(paymentRepository).findByIdAndTenantIdForUpdate(transaction.getPayment().getId(), TENANT_ID);
        order.verify(entityManager).refresh(any(PaymentEntity.class));
        order.verify(repository).findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID);
        order.verify(entityManager).refresh(transaction);
    }

    @Test
    void callbackTechnicalFailureDuringLeaseDoesNotInvalidateSuccessfulExecutionSnapshot() {
        final PaymentTransactionEntity current = transaction();
        final PaymentEntity payment = current.getPayment();
        payment.setLeaseToken(UUID.randomUUID());
        payment.setLeaseExpiresAt(OffsetDateTime.parse("2026-12-10T12:05:00Z"));
        when(paymentRepository.executionTime()).thenReturn(Instant.parse("2026-12-10T12:00:00Z"));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));

        service.recordProviderExecutionFailure(current, ProviderExecutionFailure.UNAVAILABLE);

        assertThat(current.getStatusDetails()).isNull();
        assertThat(current.getPspData()).isNull();
        verify(providerExecutionMessages, never()).message(any());

        final PaymentResult createdSession = new PaymentResult("provider",
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of("orderId", "order-1"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("AWAITING_CUSTOMER", "Awaiting approval"), null);
        final PaymentTransitionOutcome outcome = service.applyExecutionResult(current, createdSession, 0L);

        assertThat(outcome.applied()).isTrue();
        assertThat(current.getPspData()).containsEntry("orderId", "order-1");
    }

    @Test
    void expiredLeaseDoesNotHideCallbackTechnicalFailure() {
        final PaymentTransactionEntity current = transaction();
        final PaymentEntity payment = current.getPayment();
        payment.setLeaseToken(UUID.randomUUID());
        payment.setLeaseExpiresAt(OffsetDateTime.parse("2026-12-10T11:59:00Z"));
        when(paymentRepository.executionTime()).thenReturn(Instant.parse("2026-12-10T12:00:00Z"));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(repository.findByIdAndTenantIdForUpdate(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        when(providerExecutionMessages.message(ProviderExecutionFailure.UNAVAILABLE)).thenReturn("Provider unavailable");

        service.recordProviderExecutionFailure(current, ProviderExecutionFailure.UNAVAILABLE);

        assertThat(current.getStatusDetails().getCode()).isEqualTo("PROVIDER_UNAVAILABLE");
    }

    @ParameterizedTest
    @EnumSource(value = PaymentTransactionStatus.class, names = {"SUCCESS", "FAILED"})
    void resolveRecordsOperatorAndFinalizesOnlyAwaitingReconciliation(final PaymentTransactionStatus status) {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setPayment(payment);
        transaction.setPspData(Map.of("orderId", "order-1"));
        transaction.setStatusDetails(new StatusDetails().code("RECONCILIATION_REQUIRED").message("Unknown"));
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentRepository.executionTime()).thenReturn(Instant.parse("2026-12-10T12:00:00Z"));

        service.resolve(TENANT_ID, transaction.getId(), status, "  Verified with PSP  ", "operator-1");

        assertThat(transaction.getStatus()).isEqualTo(status);
        assertThat(transaction.getResolvedBy()).isEqualTo("operator-1");
        assertThat(transaction.getResolutionReason()).isEqualTo("Verified with PSP");
        assertThat(transaction.getResolvedAt().toInstant()).isEqualTo(Instant.parse("2026-12-10T12:00:00Z"));
        assertThat(transaction.getPspData()).containsEntry("orderId", "order-1");
        verify(paymentEventPublisher).publishFinalized(payment, transaction);
        if (status == PaymentTransactionStatus.SUCCESS) {
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CLOSED);
            verify(paymentEventPublisher).publishClosed(payment, transaction);
            verify(duplicatePaymentSuccessOutboxRepository).recordDuplicateSuccess(eq(TENANT_ID), eq(payment.getId()), eq(transaction.getId()), nullable(String.class));
        } else {
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.READY);
            verify(paymentEventPublisher, never()).publishClosed(any(), any());
            verify(duplicatePaymentSuccessOutboxRepository, never()).recordDuplicateSuccess(any(), any(), any(), nullable(String.class));
        }
    }

    @Test
    void resolveRejectsTransactionChangedByWebhook() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setPayment(payment);
        transaction.setStatus(PaymentTransactionStatus.SUCCESS);
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));

        assertThatThrownBy(() -> service.resolve(TENANT_ID, transaction.getId(), PaymentTransactionStatus.FAILED,
                "verified", "operator-1")).isInstanceOf(ConflictException.class);
        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void resolveRejectsPendingTransactionWithoutReconciliation() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setPayment(payment);
        transaction.setStatusDetails(new StatusDetails().code("AWAITING_CUSTOMER").message("Awaiting"));
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        assertThatThrownBy(() -> service.resolve(TENANT_ID, transaction.getId(), PaymentTransactionStatus.FAILED,
                "verified", "operator-1")).isInstanceOf(ConflictException.class);
        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void resolveRejectsAnotherTenantsTransaction() {
        final UUID id = UUID.randomUUID();
        when(repository.findByIdAndTenantId(id, TENANT_ID)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.resolve(TENANT_ID, id, PaymentTransactionStatus.SUCCESS, "verified", "operator"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void temporaryProviderFailureDoesNotHideRequiredReconciliation() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setStatusDetails(new StatusDetails().code("RECONCILIATION_REQUIRED").message("Unknown"));
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        service.recordExecutionFailure(transaction, ProviderExecutionFailure.UNAVAILABLE, 0L);
        assertThat(transaction.getStatusDetails().getCode()).isEqualTo("RECONCILIATION_REQUIRED");
    }

    @Test
    void pendingProviderResultCannotClearRequiredReconciliation() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setStatusDetails(new StatusDetails().code("RECONCILIATION_REQUIRED").message("Unknown"));
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        final PaymentTransitionOutcome outcome = service.applyExecutionResult(transaction,
                result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING), 0L);
        assertThat(outcome.applied()).isFalse();
        assertThat(transaction.getStatusDetails().getCode()).isEqualTo("RECONCILIATION_REQUIRED");
    }

    @Test
    void confirmedProviderSuccessCanResolveRequiredReconciliation() {
        final PaymentTransactionEntity transaction = transaction();
        final PaymentEntity payment = transaction.getPayment();
        transaction.setStatusDetails(new StatusDetails().code("RECONCILIATION_REQUIRED").message("Unknown"));
        when(repository.findByIdAndTenantIdForUpdate(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        service.applyResult(transaction, result(io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS));
        assertThat(transaction.getStatus()).isEqualTo(PaymentTransactionStatus.SUCCESS);
        verify(paymentEventPublisher).publishFinalized(payment, transaction);
    }

    private static PaymentResult result(
            final io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus status) {
        return new PaymentResult(
                "provider",
                status,
                Map.of("providerReference", "reference"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails(status.name(), "Provider result"),
                null);
    }

    private static PaymentTransactionEntity transaction() {
        return PaymentTransactionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .payment(PaymentEntity.builder()
                        .id(UUID.randomUUID())
                        .tenantId(TENANT_ID)
                        .status(PaymentStatus.READY)
                        .build())
                .status(PaymentTransactionStatus.PENDING)
                .version(0L)
                .build();
    }
}
