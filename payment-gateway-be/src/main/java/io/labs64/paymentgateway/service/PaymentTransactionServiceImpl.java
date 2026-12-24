package io.labs64.paymentgateway.service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.message.PaymentTransactionMessages;
import io.labs64.paymentgateway.message.ProviderExecutionMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.model.PaymentType;
import io.labs64.paymentgateway.model.StatusDetails;
import io.labs64.paymentgateway.psp.spi.PaymentStatusDetailCodes;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderResult;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.DuplicatePaymentSuccessOutboxRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import io.labs64.paymentgateway.service.filter.PaymentTransactionFilter;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static io.labs64.paymentgateway.domain.PaymentTransactionStatuses.isTerminal;
import static io.labs64.paymentgateway.psp.spi.PaymentStatusDetailCodes.PROCESSING;
import static io.labs64.paymentgateway.psp.spi.PaymentStatusDetailCodes.PROVIDER_AUTHENTICATION_FAILED;
import static io.labs64.paymentgateway.psp.spi.PaymentStatusDetailCodes.PROVIDER_RESPONSE_INVALID;
import static io.labs64.paymentgateway.psp.spi.PaymentStatusDetailCodes.PROVIDER_UNAVAILABLE;

/**
 * Implementation of {@link PaymentTransactionService}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentTransactionServiceImpl implements PaymentTransactionService {
    private final PaymentTransactionRepository repository;
    private final PaymentRepository paymentRepository;
    private final PaymentTransactionMessages msg;
    private final PaymentMessages paymentMessages;
    private final ProviderExecutionMessages providerExecutionMessages;
    private final EntityManager entityManager;
    private final PaymentEventPublisher paymentEventPublisher;
    private final CheckoutSessionService checkoutSessionService;
    private final PaymentNextActionService paymentNextActionService;
    private final DuplicatePaymentSuccessOutboxRepository duplicatePaymentSuccessOutboxRepository;

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentTransactionEntity> find(final String tenantId, final UUID id) {
        log.debug("Find payment transaction for id={}", id);
        return repository.findByIdAndTenantId(id, tenantId);
    }

    @Override
    @Transactional(readOnly = true)
    public PaymentTransactionEntity get(final String tenantId, final UUID id) {
        log.debug("Get payment transaction for id={}", id);
        return find(tenantId, id).orElseThrow(() -> new NotFoundException(msg.notFound(id)));
    }

    @Override
    @Transactional
    public PaymentTransactionEntity resolve(final String tenantId, final UUID id,
            final PaymentTransactionStatus status, final String reason, final String actor) {
        if (status == null || PaymentTransactionStatus.PENDING.equals(status)
                || reason == null || reason.isBlank() || reason.length() > 500
                || actor == null || actor.isBlank()) {
            throw new ValidationException("A verified outcome, reason and operator are required.");
        }

        final PaymentTransactionEntity reference = repository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));
        final UUID paymentId = reference.getPaymentId();
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(paymentId, tenantId)
                .orElseThrow(() -> new NotFoundException(paymentMessages.notFound(paymentId)));
        entityManager.refresh(payment);

        final PaymentTransactionEntity transaction = repository.findByIdAndTenantIdForUpdate(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));
        entityManager.refresh(transaction);

        if (!paymentId.equals(transaction.getPaymentId())
                || !PaymentTransactionStatus.PENDING.equals(transaction.getStatus())
                || (!transaction.isProviderCallInProgress()
                        && (transaction.getStatusDetails() == null
                        || !PaymentStatusDetailCodes.RECONCILIATION_REQUIRED
                                .equals(transaction.getStatusDetails().getCode())))) {
            throw new ConflictException("Payment transaction is not awaiting reconciliation.");
        }

        final Instant now = paymentRepository.executionTime();
        if (payment.getLeaseToken() != null && payment.getLeaseExpiresAt() != null
                && payment.getLeaseExpiresAt().toInstant().isAfter(now)) {
            throw new ConflictException("Payment execution is still in progress.");
        }

        final boolean alreadyClosed = PaymentStatus.CLOSED.equals(payment.getStatus());
        if (PaymentTransactionStatus.SUCCESS.equals(status) && PaymentType.ONE_TIME.equals(payment.getType())) {
            duplicatePaymentSuccessOutboxRepository.recordDuplicateSuccess(tenantId, paymentId, transaction.getId(),
                    CorrelationContextHolder.get().orElse(null));
        }

        transaction.setStatus(status);
        transaction.setStatusDetails(StatusDetails.builder()
                .code(PaymentTransactionStatus.SUCCESS.equals(status) ? "COMPLETED" : "PAYMENT_FAILED")
                .message("Payment outcome confirmed by an operator.").build());
        transaction.setResolvedBy(actor);
        transaction.setProviderCallInProgress(false);
        transaction.setResolvedAt(now.atOffset(ZoneOffset.UTC));
        transaction.setResolutionReason(reason.trim());
        clearNextAction(transaction);

        if (PaymentTransactionStatus.SUCCESS.equals(status)) {
            payment.setStatus(PaymentType.ONE_TIME.equals(payment.getType()) ? PaymentStatus.CLOSED : PaymentStatus.READY);
        }

        paymentEventPublisher.publishFinalized(payment, transaction);
        if (PaymentTransactionStatus.SUCCESS.equals(status) && PaymentType.ONE_TIME.equals(payment.getType())
                && !alreadyClosed) {
            paymentEventPublisher.publishClosed(payment, transaction);
        }

        return transaction;
    }

    @Override
    @Transactional(readOnly = true)
    public Page<PaymentTransactionEntity> list(
            final String tenantId,
            final PaymentTransactionFilter filter,
            final Pageable pageable) {
        log.debug("Loading payment transactions for filter={}", filter);

        final UUID paymentId = filter != null ? filter.paymentId() : null;
        final PaymentTransactionStatus status = filter != null ? filter.status() : null;
        final Page<PaymentTransactionEntity> result = repository.searchByTenantId(tenantId, paymentId, status, pageable);

        log.debug("Found {} payment transactions for filter={}", result.getTotalElements(), filter);

        return result;
    }

    @Override
    @Transactional
    public PaymentTransactionEntity create(final String tenantId, final PaymentTransactionEntity entity) {
        log.info("Creating payment transaction");

        if (entity == null) {
            throw new ValidationException(msg.required());
        }

        if (entity.getPayment() == null) {
            throw new ValidationException(msg.paymentRequired());
        }

        entity.setTenantId(tenantId);
        entity.setPaymentId(entity.getPayment().getId());

        final PaymentTransactionEntity saved = repository.save(entity);

        log.info("Payment transaction created | id={}", saved.getId());

        return saved;
    }

    @Override
    @Transactional
    public PaymentTransactionEntity update(
            final String tenantId,
            final UUID id,
            final Consumer<PaymentTransactionEntity> updater) {
        log.info("Updating payment transaction | id={}", id);

        return find(tenantId, id)
                .map((pt) -> {
                    updater.accept(pt);
                    log.debug("Update payment transaction | id={}", pt.getId());
                    return pt;
                })
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));
    }

    @Override
    @Transactional
    public PaymentTransactionEntity updateIfNonTerminal(
            final String tenantId,
            final UUID id,
            final Consumer<PaymentTransactionEntity> updater) {
        log.info("Updating non-terminal payment transaction | id={}", id);
        return updateLocked(tenantId, id, false, updater);
    }

    private PaymentTransactionEntity updateLocked(
            final String tenantId,
            final UUID id,
            final boolean confirmedSuccess,
            final Consumer<PaymentTransactionEntity> updater) {
        final PaymentTransactionEntity reference = repository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));

        return updateLocked(reference, confirmedSuccess, null, false, updater).transaction();
    }

    private PaymentTransitionOutcome updateLocked(
            final PaymentTransactionEntity suppliedReference,
            final boolean confirmedSuccess,
            final Long expectedVersion,
            final boolean checkVersion,
            final Consumer<PaymentTransactionEntity> updater) {
        return updateLocked(suppliedReference, confirmedSuccess, expectedVersion, checkVersion, updater, false);
    }

    private PaymentTransitionOutcome updateLocked(
            final PaymentTransactionEntity suppliedReference,
            final boolean confirmedSuccess,
            final Long expectedVersion,
            final boolean checkVersion,
            final Consumer<PaymentTransactionEntity> updater,
            final boolean preserveReconciliation) {
        final String tenantId = suppliedReference.getTenantId();
        final UUID id = suppliedReference.getId();

        // Payment identity is immutable; callers normally already loaded this
        // reference.
        final boolean hasPaymentIdentity = suppliedReference.getPaymentId() != null
                || suppliedReference.getPayment() != null;
        final PaymentTransactionEntity reference = hasPaymentIdentity
                ? suppliedReference
                : repository.findByIdAndTenantId(id, tenantId)
                        .orElseThrow(() -> new NotFoundException(msg.notFound(id)));
        final UUID paymentId = reference.getPaymentId() != null
                ? reference.getPaymentId()
                : reference.getPayment().getId();
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(paymentId, tenantId)
                .orElseThrow(() -> new NotFoundException(paymentMessages.notFound(paymentId)));

        entityManager.refresh(payment);

        final PaymentTransactionEntity transaction = repository
                .findByIdAndTenantIdForUpdate(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));

        entityManager.refresh(transaction);

        if (!paymentId.equals(transaction.getPayment().getId())) {
            throw new ValidationException("Payment transaction does not belong to the locked payment.");
        }

        if (isTerminal(transaction.getStatus())
                && !(confirmedSuccess && PaymentTransactionStatus.FAILED.equals(transaction.getStatus()))) {
            log.info("Ignoring update of terminal payment transaction | id={}, status={}",
                    id, transaction.getStatus());
            return new PaymentTransitionOutcome(transaction, false);
        }

        if (checkVersion && !Objects.equals(expectedVersion, transaction.getVersion())) {
            log.info("Ignoring stale execution update | id={}, expectedVersion={}, currentVersion={}",
                    id, expectedVersion, transaction.getVersion());

            return new PaymentTransitionOutcome(transaction, false);
        }

        if (preserveReconciliation && requiresReconciliation(transaction)) {
            return new PaymentTransitionOutcome(transaction, false);
        }

        updater.accept(transaction);
        log.debug("Update non-terminal payment transaction | id={}", transaction.getId());
        return new PaymentTransitionOutcome(transaction, true);
    }

    @Override
    @Transactional
    public PaymentTransactionEntity recordProviderExecutionFailure(
            final PaymentTransactionEntity transaction,
            final ProviderExecutionFailure failure) {
        return updateIfNonTerminal(
                transaction.getTenantId(),
                transaction.getId(),
                lockedTransaction -> {
                    final PaymentEntity payment = lockedTransaction.getPayment();
                    if (failure != ProviderExecutionFailure.RECONCILIATION_REQUIRED
                            && payment.getLeaseToken() != null && payment.getLeaseExpiresAt() != null
                            && payment.getLeaseExpiresAt().toInstant().isAfter(paymentRepository.executionTime())) {
                        log.info("Ignoring callback technical failure during active execution | id={}", lockedTransaction.getId());
                        return;
                    }

                    if (requiresReconciliation(lockedTransaction)
                            && failure != ProviderExecutionFailure.RECONCILIATION_REQUIRED) {
                        return;
                    }

                    lockedTransaction.setStatusDetails(StatusDetails.builder()
                            .code(statusDetailCode(failure))
                            .message(providerExecutionMessages.message(failure))
                            .build());
                });
    }

    @Override
    @Transactional
    public PaymentTransitionOutcome recordExecutionFailure(
            final PaymentTransactionEntity transaction,
            final ProviderExecutionFailure failure,
            final Long expectedVersion) {
        return updateLocked(transaction, false, expectedVersion, true,
                locked -> {
                    if (requiresReconciliation(locked) && failure != ProviderExecutionFailure.RECONCILIATION_REQUIRED) {
                        return;
                    }
                    locked.setStatusDetails(StatusDetails.builder()
                        .code(statusDetailCode(failure))
                        .message(providerExecutionMessages.message(failure))
                        .build());
                });
    }

    private static boolean requiresReconciliation(final PaymentTransactionEntity transaction) {
        return transaction.getStatusDetails() != null
                && PaymentStatusDetailCodes.RECONCILIATION_REQUIRED
                        .equals(transaction.getStatusDetails().getCode());
    }

    @Override
    @Transactional
    public PaymentTransactionEntity applyResult(
            final PaymentTransactionEntity transaction,
            final ProviderResult result) {
        return applyResultOutcome(transaction, result, null, false).transaction();
    }

    @Override
    @Transactional
    public PaymentTransitionOutcome applyExecutionResult(
            final PaymentTransactionEntity transaction,
            final ProviderResult result,
            final Long expectedVersion) {
        return applyResultOutcome(transaction, result, expectedVersion,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING.equals(result.status()));
    }

    private PaymentTransitionOutcome applyResultOutcome(
            final PaymentTransactionEntity transaction,
            final ProviderResult result,
            final Long expectedVersion,
            final boolean checkVersion) {
        final PaymentTransactionStatus resultStatus = PaymentContextMapper.toModelTransactionStatus(result.status());

        return updateLocked(
                transaction,
                PaymentTransactionStatus.SUCCESS.equals(resultStatus),
                expectedVersion,
                checkVersion,
                lockedTransaction -> {
                    final PaymentEntity payment = lockedTransaction.getPayment();
                    final boolean alreadyClosed = PaymentStatus.CLOSED.equals(payment.getStatus());
                    if (PaymentTransactionStatus.SUCCESS.equals(resultStatus)
                            && PaymentType.ONE_TIME.equals(payment.getType())) {
                        duplicatePaymentSuccessOutboxRepository.recordDuplicateSuccess(lockedTransaction.getTenantId(),
                                payment.getId(), lockedTransaction.getId(), CorrelationContextHolder.get().orElse(null));
                    }
                    lockedTransaction.setStatus(resultStatus);
                    lockedTransaction.setStatusDetails(toStatusDetails(result.statusDetails()));
                    lockedTransaction.setPspData(result.pspData());

                    final boolean isPaymentTypeOneTime = PaymentType.ONE_TIME.equals(payment.getType());

                    if (PaymentTransactionStatus.SUCCESS.equals(resultStatus)) {
                        payment.setStatus(isPaymentTypeOneTime ? PaymentStatus.CLOSED : PaymentStatus.READY);
                    }

                    // A processing update invalidates the previous customer action. An execute
                    // result can subsequently supply a replacement action in this transaction.
                    if (isTerminal(resultStatus) || (result.statusDetails() != null
                            && PROCESSING.equals(result.statusDetails().code()))) {
                        clearNextAction(lockedTransaction);
                    }

                    if (isTerminal(resultStatus)) {
                        paymentEventPublisher.publishFinalized(payment, lockedTransaction);
                    }

                    if (PaymentTransactionStatus.SUCCESS.equals(resultStatus) && isPaymentTypeOneTime && !alreadyClosed) {
                        paymentEventPublisher.publishClosed(payment, lockedTransaction);
                    }
                }, PaymentTransactionStatus.PENDING.equals(resultStatus) && !result.reconciliationResolved());
    }

    private void clearNextAction(final PaymentTransactionEntity transaction) {
        checkoutSessionService.findByPaymentTransactionId(transaction.getTenantId(), transaction.getId())
                .ifPresent(session -> checkoutSessionService.updateNextAction(
                        session.getTenantId(), session.getId(), null));

        paymentNextActionService.deleteByTransactionId(transaction.getId());
    }

    private static String statusDetailCode(final ProviderExecutionFailure failure) {
        return switch (failure) {
            case UNAVAILABLE -> PROVIDER_UNAVAILABLE;
            case AUTHENTICATION_FAILED -> PROVIDER_AUTHENTICATION_FAILED;
            case INVALID_RESPONSE -> PROVIDER_RESPONSE_INVALID;
            case RECONCILIATION_REQUIRED -> PaymentStatusDetailCodes.RECONCILIATION_REQUIRED;
        };
    }

    private static StatusDetails toStatusDetails(
            final io.labs64.paymentgateway.psp.spi.StatusDetails source) {
        if (source == null) {
            return null;
        }
        return StatusDetails.builder().code(source.code()).message(source.message()).build();
    }
}
