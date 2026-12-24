package io.labs64.paymentgateway.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.labs64.paymentgateway.correlation.CorrelationEntityType;
import io.labs64.paymentgateway.entity.CheckoutSessionEntity;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentNextActionEntity;
import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.exception.PaymentInProgressException;
import io.labs64.paymentgateway.exception.PaymentOutcomeUnknownException;
import io.labs64.paymentgateway.exception.PreExecutionValidationException;
import io.labs64.paymentgateway.exception.PaymentNotPayableException;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.message.PaymentTransactionMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.model.PaymentType;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.CheckoutPreparationContext;
import io.labs64.paymentgateway.psp.spi.CheckoutSessionDraft;
import io.labs64.paymentgateway.psp.spi.PaymentContext;
import io.labs64.paymentgateway.psp.spi.PaymentExecutionRequest;
import io.labs64.paymentgateway.psp.spi.PaymentNextAction;
import io.labs64.paymentgateway.psp.spi.PaymentNextActionType;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.ProviderCheckout;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutSupport;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.repository.PaymentNextActionRepository;
import io.labs64.paymentgateway.repository.PaymentProviderRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static io.labs64.paymentgateway.domain.PaymentTransactionStatuses.isTerminal;

/**
 * Coordinates persisted payment attempts and execution leases in short transactions.
 * Provider execution belongs to the caller and must happen outside these transactions.
 */
@Service
@RequiredArgsConstructor
public class PaymentExecutionService {

    // Bounds abandoned execution after a process restart; it is not PSP session expiry.
    @Value("${payment-gateway.execution-lease-duration:PT5M}")
    private String executionLeaseDuration = "PT5M";

    private final PaymentRepository paymentRepository;
    private final PaymentProviderRepository paymentProviderRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final PaymentNextActionRepository nextActionRepository;
    private final CorrelationTraceService correlationTraceService;
    private final PaymentTransactionService transactionService;
    private final PaymentNextActionService paymentNextActionService;
    private final CheckoutSessionService checkoutSessionService;
    private final CheckoutCallbackUrlFactory checkoutCallbackUrlFactory;
    private final PaymentContextMapper paymentContextMapper;
    private final PaymentDefinitionService paymentDefinitionService;
    private final PaymentProviderRegistry providerRegistry;
    private final PaymentMessages msg;
    private final PaymentTransactionMessages transactionMessages;

    /** Immutable execution input; no managed entities cross the provider call. */
    public record PreparedAttempt(
            String tenantId,
            UUID paymentId,
            UUID transactionId,
            Long transactionVersion,
            UUID executionToken,
            PaymentProvider provider,
            PaymentContext context) { }

    @Transactional
    public PreparedAttempt prepare(final String tenantId, final UUID id, final PaymentExecutionRequest request) {
        final PaymentEntity payment = lockPayment(tenantId, id);

        final OffsetDateTime now = paymentRepository.executionTime().atOffset(ZoneOffset.UTC);
        if (payment.getLeaseToken() != null && payment.getLeaseExpiresAt() != null
                && payment.getLeaseExpiresAt().isAfter(now)) {
            throw new PaymentInProgressException(msg.inProgress());
        }

        ensurePayable(payment);

        final Duration leaseDuration = Duration.parse(executionLeaseDuration);
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalStateException("Payment execution lease duration must be positive.");
        }

        final PaymentProviderEntity config = paymentProviderRepository
                .findByTenantIdAndIdForUpdate(tenantId, payment.getPaymentProviderId())
                .orElseThrow(() -> new PaymentNotPayableException(msg.notPayable(payment.getId())));
        payment.setPaymentProvider(config);
        requirePayableProvider(payment);
        final PaymentProvider provider = providerRegistry.getProvider(config.getProvider());
        final CheckoutSessionDraft draft;
        try {
            draft = prepareCheckoutSessionDraft(payment, config, provider, request).orElse(null);
        } catch (ProviderValidationException exception) {
            // The transaction and provider-call marker have not been created yet.
            throw new PreExecutionValidationException(exception);
        }

        final Optional<PaymentTransactionEntity> active = PaymentType.ONE_TIME.equals(payment.getType())
                ? paymentTransactionRepository.findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(
                        tenantId, id, PaymentTransactionStatus.PENDING) : Optional.empty();

        final PaymentTransactionEntity transaction;
        final CheckoutSessionEntity session;

        if (active.isPresent()) {
            transaction = active.get();
            session = checkoutSessionService.findByPaymentTransactionId(tenantId, transaction.getId()).orElse(null);

            if ((draft == null) != (session == null)) {
                throw new ConflictException(msg.activeAttemptConflict());
            }
            if (draft != null && session != null && !Objects.equals(draft.payload(), session.getPayload())) {
                throw new ConflictException(msg.activeAttemptConflict());
            }
        } else {
            transaction = createPendingTransaction(tenantId, payment);
            session = draft != null ? createCheckoutSession(transaction, draft) : null;
        }

        ProviderCheckout checkout = null;

        if (session != null) {
            checkout = new ProviderCheckout(paymentContextMapper.toCheckoutSession(session),
                    checkoutCallbackUrlFactory.create(config.getProvider(), session.getId()));
        }

        PaymentContext context = paymentContextMapper.toContext(payment, transaction, config, request, checkout);

        if (session != null && session.getNextAction() != null) {
            context = new PaymentContext(context.payment(), context.transaction(), context.provider(),
                    context.request(), context.checkout(), fromNextActionData(session.getNextAction()));
        } else if (session == null && active.isPresent()) {
            final Optional<PaymentNextActionEntity> savedAction = nextActionRepository.findByTransaction_Id(transaction.getId());

            if (savedAction.isPresent()) {
                final PaymentNextActionEntity action = savedAction.get();
                final PaymentNextAction nextAction = new PaymentNextAction(
                        PaymentNextActionType.valueOf(action.getType()), action.getDetails());

                context = new PaymentContext(context.payment(), context.transaction(), context.provider(),
                        context.request(), context.checkout(), nextAction);
            }
        }

        // The adapter decides whether it can safely continue an existing attempt.
        context = new PaymentContext(context.payment(), context.transaction(), context.provider(),
                context.request(), context.checkout(), context.nextAction(), active.isPresent());

        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        payment.setLeaseExpiresAt(now.plus(leaseDuration));
        transaction.setProviderCallInProgress(true);

        // Capture the version that will be committed before invoking the provider.
        paymentTransactionRepository.flush();

        return new PreparedAttempt(tenantId, id, transaction.getId(), transaction.getVersion(), token, provider, context);
    }

    @Transactional
    public PayPaymentResponse complete(final PreparedAttempt attempt, final PaymentResult result) {
        final PaymentEntity payment = lockPayment(attempt.tenantId(), attempt.paymentId());
        if (!attempt.executionToken().equals(payment.getLeaseToken())) {
            if (io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS.equals(result.status())) {
                final PaymentTransactionEntity current = transactionService.applyResult(findTransaction(attempt), result);
                current.getPayment().getPaymentProvider().getProvider();
                return new PayPaymentResponse(current.getPayment(), current, null);
            }
            throw new PaymentOutcomeUnknownException(msg.outcomeUnknown());
        }

        final PaymentTransactionEntity transaction = findTransaction(attempt);
        final boolean previouslyUncertain = attempt.context() != null && attempt.context().transaction() != null
                && attempt.context().transaction().reconciliationRequired();
        final boolean unresolved = previouslyUncertain && !result.reconciliationResolved()
                && result.status() != io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS;
        final PaymentTransitionOutcome outcome = unresolved
                && result.status() == io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.FAILED
                ? new PaymentTransitionOutcome(transaction, false)
                : transactionService.applyExecutionResult(transaction, result, attempt.transactionVersion());
        final PaymentTransactionEntity current = outcome.transaction();
        if (io.labs64.paymentgateway.model.PaymentTransactionStatus.SUCCESS.equals(current.getStatus())
                || (outcome.applied() && !unresolved)) {
            current.setProviderCallInProgress(false);
        }
        final CheckoutSessionEntity session = isTerminal(current.getStatus()) ? null : checkoutSessionService
                .findByPaymentTransactionId(attempt.tenantId(), current.getId()).orElse(null);

        if (outcome.applied()) {
            replaceNextAction(current, session, result);
        }

        clearExecution(payment);

        final PaymentNextAction nextAction = outcome.applied()
                ? result.nextAction()
                : savedNextAction(current, session);

        // Initialize the lazy provider while the transaction is open; response mapping runs after it closes.
        current.getPayment().getPaymentProvider().getProvider();

        return new PayPaymentResponse(current.getPayment(), current, nextAction);
    }

    @Transactional
    public PayPaymentResponse recordFailure(final PreparedAttempt attempt, final ProviderExecutionFailure failure) {
        final PaymentEntity payment = lockPayment(attempt.tenantId(), attempt.paymentId());
        requireExecutionOwner(payment, attempt.executionToken());

        final PaymentTransactionEntity transaction = findTransaction(attempt);
        final PaymentTransitionOutcome outcome = transactionService.recordExecutionFailure(
                transaction, failure, attempt.transactionVersion());
        final PaymentTransactionEntity current = outcome.transaction();
        if (io.labs64.paymentgateway.model.PaymentTransactionStatus.SUCCESS.equals(current.getStatus())) {
            current.setProviderCallInProgress(false);
        }
        clearExecution(payment);

        PaymentNextAction nextAction = null;
        if (!outcome.applied() && !isTerminal(current.getStatus())) {
            final CheckoutSessionEntity session = checkoutSessionService
                    .findByPaymentTransactionId(attempt.tenantId(), current.getId()).orElse(null);
            nextAction = savedNextAction(current, session);
        }

        // Initialize the lazy provider while the transaction is open; response mapping runs after it closes.
        current.getPayment().getPaymentProvider().getProvider();

        return new PayPaymentResponse(current.getPayment(), current, nextAction);
    }

    @Transactional
    public void releaseExecution(final PreparedAttempt attempt) {
        final PaymentEntity payment = lockPayment(attempt.tenantId(), attempt.paymentId());
        if (attempt.executionToken().equals(payment.getLeaseToken())) {
            clearExecution(payment);
        }
    }

    private PaymentTransactionEntity findTransaction(final PreparedAttempt attempt) {
        return paymentTransactionRepository.findByIdAndTenantId(attempt.transactionId(), attempt.tenantId())
                .orElseThrow(() -> new NotFoundException(transactionMessages.notFound(attempt.transactionId())));
    }

    private PaymentNextAction savedNextAction(
            final PaymentTransactionEntity transaction,
            final CheckoutSessionEntity session) {
        if (isTerminal(transaction.getStatus())) {
            return null;
        }

        if (session != null) {
            return session.getNextAction() == null ? null : fromNextActionData(session.getNextAction());
        }

        return nextActionRepository.findByTransaction_Id(transaction.getId())
                .map(action -> new PaymentNextAction(PaymentNextActionType.valueOf(action.getType()), action.getDetails()))
                .orElse(null);
    }

    private void requireExecutionOwner(final PaymentEntity payment, final UUID token) {
        if (!token.equals(payment.getLeaseToken())) {
            throw new PaymentOutcomeUnknownException(msg.outcomeUnknown());
        }
    }

    private void clearExecution(final PaymentEntity payment) {
        payment.setLeaseToken(null);
        payment.setLeaseExpiresAt(null);
    }

    private PaymentEntity lockPayment(final String tenantId, final UUID id) {
        return paymentRepository.findByIdAndTenantIdForUpdate(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));
    }

    private void ensurePayable(final PaymentEntity payment) {
        if (!PaymentStatus.READY.equals(payment.getStatus())) {
            throw new PaymentNotPayableException(msg.notPayable(payment.getId()));
        }
    }

    private PaymentTransactionEntity createPendingTransaction(final String tenantId, final PaymentEntity payment) {
        final PaymentTransactionEntity transaction = transactionService.create(tenantId,
                PaymentTransactionEntity.builder()
                        .payment(payment)
                        .tenantId(tenantId)
                        .status(PaymentTransactionStatus.PENDING)
                        .build());
        correlationTraceService.attach(CorrelationEntityType.PAYMENT_TRANSACTION, transaction.getId());

        return transaction;
    }

    private PaymentProviderEntity requirePayableProvider(final PaymentEntity payment) {
        final PaymentProviderEntity paymentProvider = payment.getPaymentProvider();

        if (paymentProvider == null) {
            throw new PaymentNotPayableException(msg.notPayable(payment.getId()));
        }

        if (!paymentProvider.isActive()) {
            throw new PaymentNotPayableException(msg.inactivePaymentProvider(paymentProvider.getProvider()));
        }

        final String provider = paymentProvider.getProvider();

        if (paymentDefinitionService.findEnabled(provider).isEmpty()) {
            throw new PaymentNotPayableException(msg.providerDisabled(provider));
        }

        return paymentProvider;
    }

    private Optional<CheckoutSessionDraft> prepareCheckoutSessionDraft(
            final PaymentEntity payment,
            final PaymentProviderEntity paymentProvider,
            final PaymentProvider provider,
            final PaymentExecutionRequest request) {
        if (!(provider instanceof ProviderCheckoutSupport checkoutSupport)) {
            return Optional.empty();
        }

        final CheckoutPreparationContext context = paymentContextMapper
                .toCheckoutPreparationContext(payment, paymentProvider, request);

        return checkoutSupport.prepareCheckoutSession(context);
    }

    private CheckoutSessionEntity createCheckoutSession(
            final PaymentTransactionEntity transaction,
            final CheckoutSessionDraft draft) {
        return checkoutSessionService.create(transaction, draft.payload(), draft.expiresAt());
    }

    private void replaceNextAction(
            final PaymentTransactionEntity transaction,
            final CheckoutSessionEntity session,
            final PaymentResult result) {
        // Terminal cleanup is owned by the transaction service, including webhook transitions.
        if (isTerminal(transaction.getStatus())) {
            return;
        }

        if (session != null) {
            checkoutSessionService.updateNextAction(session.getTenantId(), session.getId(),
                    result.nextAction() == null ? null : toNextActionData(result.nextAction()));
        } else if (result.nextAction() != null) {
            paymentNextActionService.create(transaction, result.nextAction());
        } else {
            paymentNextActionService.deleteByTransactionId(transaction.getId());
        }
    }

    @SuppressWarnings("unchecked")
    private PaymentNextAction fromNextActionData(final Map<String, Object> data) {
        // This envelope is written by toNextActionData; provider-specific details remain opaque.
        return new PaymentNextAction(
                PaymentNextActionType.valueOf((String) data.get("type")),
                (Map<String, Object>) data.get("details"));
    }

    private Map<String, Object> toNextActionData(final PaymentNextAction nextAction) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", nextAction.type().name());
        data.put("details", nextAction.details());

        return data;
    }
}
