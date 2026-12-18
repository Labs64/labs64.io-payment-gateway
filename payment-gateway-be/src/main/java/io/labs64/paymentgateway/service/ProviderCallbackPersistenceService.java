package io.labs64.paymentgateway.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.labs64.paymentgateway.correlation.CorrelationConstants;
import io.labs64.paymentgateway.correlation.CorrelationEntityType;
import io.labs64.paymentgateway.entity.CheckoutSessionEntity;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookContext;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutContext;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderResult;
import io.labs64.paymentgateway.psp.spi.StatusDetails;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import io.labs64.paymentgateway.repository.CheckoutSessionRepository;
import io.labs64.paymentgateway.repository.CorrelationTraceRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Prepares detached SPI contexts and persists webhook/checkout outcomes in short
 * transactions. Provider operations belong to the calling orchestration services.
 */
@Service
@RequiredArgsConstructor
public class ProviderCallbackPersistenceService {

    private final CheckoutSessionRepository checkoutSessionRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final CorrelationTraceRepository correlationTraceRepository;
    private final PaymentContextMapper paymentContextMapper;
    private final PaymentTransactionService transactionService;
    private final PaymentRepository paymentRepository;

    @Value("${payment-gateway.execution-lease-duration:PT5M}")
    private String executionLeaseDuration = "PT5M";

    public record TransactionReference(String tenantId, UUID paymentId, UUID transactionId) { }

    public record PreparedWebhook(
            TransactionReference transaction,
            PaymentWebhookContext context,
            PaymentWebhookResult completedResult) { }

    public record PreparedCheckout(
            TransactionReference transaction,
            UUID sessionId,
            ProviderCheckoutContext context) { }

    /** A null token means another invocation owns the provider call. */
    public record ProviderCall(UUID token, Long version, boolean previouslyUncertain, boolean previousMarker) { }

    @Transactional
    public ProviderCall beginProviderCall(final TransactionReference reference) {
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(reference.paymentId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment not found."));
        final PaymentTransactionEntity transaction = paymentTransactionRepository
                .findByIdAndTenantIdForUpdate(reference.transactionId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment transaction not found."));
        if (!reference.paymentId().equals(transaction.getPaymentId())) {
            throw new ValidationException("Payment transaction does not belong to the payment.");
        }

        final OffsetDateTime now = paymentRepository.executionTime().atOffset(ZoneOffset.UTC);
        if (payment.getLeaseToken() != null && payment.getLeaseExpiresAt() != null
                && payment.getLeaseExpiresAt().isAfter(now)) {
            return new ProviderCall(null, transaction.getVersion(), true, transaction.isProviderCallInProgress());
        }

        final boolean previousMarker = transaction.isProviderCallInProgress();
        final boolean previous = previousMarker
                || transaction.getStatus() != io.labs64.paymentgateway.model.PaymentTransactionStatus.PENDING
                || (transaction.getStatusDetails() != null && "RECONCILIATION_REQUIRED".equals(transaction.getStatusDetails().getCode()));
        final Duration duration = Duration.parse(executionLeaseDuration);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalStateException("Payment execution lease duration must be positive.");
        }

        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        payment.setLeaseExpiresAt(now.plus(duration));
        transaction.setProviderCallInProgress(true);
        paymentTransactionRepository.flush();

        return new ProviderCall(token, transaction.getVersion(), previous, previousMarker);
    }

    @Transactional
    public boolean finishProviderCall(final TransactionReference reference, final ProviderCall call, final ProviderResult result) {
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(reference.paymentId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment not found."));
        final boolean owns = call.token() != null && call.token().equals(payment.getLeaseToken());
        if (call.token() != null && !owns && result.status() != PaymentTransactionStatus.SUCCESS) {
            return false;
        }

        final PaymentTransactionEntity transaction = findTransaction(reference);
        final boolean unresolved = call.previouslyUncertain() && !result.reconciliationResolved()
                && result.status() != PaymentTransactionStatus.SUCCESS;
        final PaymentTransitionOutcome outcome = unresolved && result.status() == PaymentTransactionStatus.FAILED
                ? new PaymentTransitionOutcome(transaction, false)
                : transactionService.applyExecutionResult(transaction, result, call.version());

        if (owns) {
            if (outcome.transaction().getStatus() == io.labs64.paymentgateway.model.PaymentTransactionStatus.SUCCESS
                    || (outcome.applied() && !unresolved)) {
                outcome.transaction().setProviderCallInProgress(false);
            }
            payment.setLeaseToken(null);
            payment.setLeaseExpiresAt(null);
        }

        return true;
    }

    @Transactional
    public void releaseProviderCall(final TransactionReference reference, final ProviderCall call) {
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(reference.paymentId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment not found."));
        if (call.token() != null && call.token().equals(payment.getLeaseToken())) {
            if (!call.previousMarker()) {
                findTransaction(reference).setProviderCallInProgress(false);
            }
            payment.setLeaseToken(null);
            payment.setLeaseExpiresAt(null);
        }
    }

    @Transactional
    public boolean failProviderCall(final TransactionReference reference, final ProviderCall call,
            final ProviderExecutionFailure failure, final boolean validationOnly) {
        final PaymentEntity payment = paymentRepository.findByIdAndTenantIdForUpdate(reference.paymentId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment not found."));
        final boolean owns = call.token() != null && call.token().equals(payment.getLeaseToken());
        if (owns && !validationOnly && failure != null) {
            transactionService.recordProviderExecutionFailure(findTransaction(reference), failure);
        }
        if (owns) {
            final PaymentTransactionEntity current = findTransaction(reference);
            if ((validationOnly && !call.previousMarker())
                    || current.getStatus() == io.labs64.paymentgateway.model.PaymentTransactionStatus.SUCCESS) {
                current.setProviderCallInProgress(false);
            }
            payment.setLeaseToken(null);
            payment.setLeaseExpiresAt(null);
        }
        return owns;
    }

    @Transactional(readOnly = true)
    public PreparedWebhook prepareWebhook(final UUID transactionId, final WebhookRequest request) {
        final PaymentTransactionEntity transaction = paymentTransactionRepository.findById(transactionId)
                .orElseThrow(() -> new NotFoundException("Payment transaction not found for ID: " + transactionId));
        final PaymentEntity payment = transaction.getPayment();

        restoreCorrelationId(transaction, payment);
        ensureWebhookProviderMatchesPaymentProvider(request, payment);

        final TransactionReference reference = reference(transaction);
        final PaymentWebhookContext context = new PaymentWebhookContext(
                paymentContextMapper.toPaymentTransaction(transaction),
                paymentContextMapper.toProviderConfig(payment.getPaymentProvider()), request);
        final PaymentWebhookResult completed = io.labs64.paymentgateway.model.PaymentTransactionStatus.SUCCESS.equals(transaction.getStatus())
                ? currentResult(request.provider(), transaction) : null;
        return new PreparedWebhook(reference, context, completed);
    }

    @Transactional(readOnly = true)
    public PreparedCheckout prepareCheckout(
            final String provider,
            final UUID sessionId,
            final Map<String, List<String>> queryParams) {
        final CheckoutSessionEntity session = checkoutSessionRepository.findById(sessionId)
                .orElseThrow(() -> new NotFoundException("Checkout session not found for ID: " + sessionId));

        ensureCheckoutProvider(provider, session.getPayment());

        return new PreparedCheckout(reference(session.getPaymentTransaction()), session.getId(), toContext(session, queryParams));
    }

    @Transactional
    public void applyResult(final TransactionReference reference, final ProviderResult result) {
        transactionService.applyResult(findTransaction(reference), result);
    }

    @Transactional
    public void recordFailure(final TransactionReference reference, final ProviderExecutionFailure failure) {
        transactionService.recordProviderExecutionFailure(findTransaction(reference), failure);
    }

    private PaymentTransactionEntity findTransaction(final TransactionReference reference) {
        final PaymentTransactionEntity current = paymentTransactionRepository
                .findByIdAndTenantId(reference.transactionId(), reference.tenantId())
                .orElseThrow(() -> new NotFoundException("Payment transaction not found for ID: " + reference.transactionId()));

        if (!reference.paymentId().equals(current.getPayment().getId())) {
            throw new ValidationException("Payment transaction does not belong to the prepared payment.");
        }

        return current;
    }

    private TransactionReference reference(final PaymentTransactionEntity transaction) {
        return new TransactionReference(transaction.getTenantId(), transaction.getPayment().getId(), transaction.getId());
    }

    private ProviderCheckoutContext toContext(
            final CheckoutSessionEntity session,
            final Map<String, List<String>> queryParams) {
        return new ProviderCheckoutContext(
                paymentContextMapper.toPayment(session.getPayment()),
                paymentContextMapper.toPaymentTransaction(session.getPaymentTransaction()),
                paymentContextMapper.toProviderConfig(session.getPayment().getPaymentProvider()),
                paymentContextMapper.toCheckoutSession(session),
                queryParams != null ? queryParams : Map.of());
    }

    private void ensureCheckoutProvider(final String provider, final PaymentEntity payment) {
        if (payment.getPaymentProvider() == null) {
            throw new ValidationException("Payment provider is not available for payment: " + payment.getId());
        }

        final String expectedProvider = payment.getPaymentProvider().getProvider();
        if (!provider.equals(expectedProvider)) {
            throw new ValidationException("Checkout provider does not match payment provider.");
        }
    }

    private static PaymentWebhookResult currentResult(
            final String provider,
            final PaymentTransactionEntity transaction) {
        final io.labs64.paymentgateway.model.StatusDetails details = transaction.getStatusDetails();

        return new PaymentWebhookResult(
                provider,
                PaymentTransactionStatus.valueOf(transaction.getStatus().name()),
                transaction.getPspData(),
                details == null ? null : new StatusDetails(details.getCode(), details.getMessage()));
    }

    private void ensureWebhookProviderMatchesPaymentProvider(final WebhookRequest request,
            final PaymentEntity payment) {
        if (payment.getPaymentProvider() == null) {
            throw new ValidationException("Payment provider is not available for payment: " + payment.getId());
        }

        final String expectedProvider = payment.getPaymentProvider().getProvider();
        if (!request.provider().equals(expectedProvider)) {
            throw new ValidationException("Webhook provider does not match payment provider.");
        }
    }

    private void restoreCorrelationId(final PaymentTransactionEntity transaction, final PaymentEntity payment) {
        correlationTraceRepository
                .findFirstByEntityTypeAndEntityIdOrderByCreatedAtDesc(
                        CorrelationEntityType.PAYMENT_TRANSACTION, transaction.getId())
                .or(() -> correlationTraceRepository.findFirstByEntityTypeAndEntityIdOrderByCreatedAtDesc(
                        CorrelationEntityType.PAYMENT, payment.getId()))
                .ifPresent(trace -> MDC.put(CorrelationConstants.MDC_CORRELATION_ID, trace.getCorrelationId()));
    }
}
