package io.labs64.paymentgateway.service;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import io.labs64.paymentgateway.correlation.CorrelationEntityType;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentType;
import io.labs64.paymentgateway.psp.spi.PaymentExecutionRequest;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.service.filter.PaymentFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Implementation of {@link PaymentService}.
 * Handles the full payment lifecycle including creation, execution, closing,
 * and retry.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentServiceImpl implements PaymentService {

    private final PaymentRepository paymentRepository;
    private final CorrelationTraceService correlationTraceService;
    private final PaymentProviderService paymentProviderService;
    private final PaymentDefinitionService paymentDefinitionService;
    private final PaymentExecutionService executionService;
    private final PaymentEventPublisher paymentEventPublisher;
    private final PaymentMessages msg;

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentEntity> find(final String tenantId, final UUID id) {
        log.debug("Find payment for tenantId={}, paymentId={}", tenantId, id);

        return paymentRepository.findByIdAndTenantId(id, tenantId);
    }

    @Override
    @Transactional(readOnly = true)
    public PaymentEntity get(final String tenantId, final UUID id) {
        log.debug("Get payment for tenantId={}, id={}", tenantId, id);

        return find(tenantId, id).orElseThrow(() -> new NotFoundException(msg.notFound(id)));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<PaymentEntity> list(final String tenantId, final PaymentFilter filter, final Pageable pageable) {
        final PaymentStatus status = (filter != null) ? filter.status() : null;
        final Page<PaymentEntity> result = paymentRepository.searchByTenantId(tenantId, status, pageable);
        log.debug("Found {} payments for tenantId={}", result.getTotalElements(), tenantId);

        return result;
    }

    @Override
    @Transactional
    public PaymentEntity create(final String tenantId, final UUID paymentProviderId, final PaymentEntity entity) {
        entity.setTenantId(tenantId);
        entity.setPaymentProvider(getActivePaymentProvider(tenantId, paymentProviderId));
        ensureRecurringAllowed(entity);
        entity.setStatus(PaymentStatus.READY);

        final PaymentEntity saved = paymentRepository.save(entity);
        if (saved.getId() != null) {
            correlationTraceService.attach(CorrelationEntityType.PAYMENT, saved.getId());
        }

        paymentEventPublisher.publishCreated(saved);
        log.info("Creating payment for tenantId={}, paymentId={}", tenantId, saved.getId());

        return saved;
    }

    @Override
    @Transactional
    public PaymentEntity update(final String tenantId, final UUID id, final Consumer<PaymentEntity> updater) {
        log.info("Updating payment for tenantId={}, paymentId={}", tenantId, id);

        final PaymentEntity entity = paymentRepository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));

        if (PaymentStatus.CLOSED.equals(entity.getStatus())) {
            throw new ConflictException(msg.cannotUpdateClosed(id));
        }

        updater.accept(entity);
        ensureRecurringAllowed(entity);

        return entity;
    }

    @Override
    @Transactional
    public PaymentEntity close(final String tenantId, final UUID id) {
        log.info("Closing payment for tenantId={}, paymentId={}", tenantId, id);

        final PaymentEntity entity = paymentRepository.findByIdAndTenantIdForUpdate(id, tenantId)
                .orElseThrow(() -> new NotFoundException(msg.notFound(id)));

        if (PaymentStatus.CLOSED.equals(entity.getStatus())) {
            throw new ConflictException(msg.cannotUpdateClosed(id));
        }

        entity.setStatus(PaymentStatus.CLOSED);
        paymentEventPublisher.publishClosed(entity, null);

        return entity;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PayPaymentResponse pay(final String tenantId, final UUID id) {
        return pay(tenantId, id, PaymentExecutionRequest.empty());
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PayPaymentResponse pay(final String tenantId, final UUID id, final PaymentExecutionRequest request) {
        final PaymentExecutionRequest executionRequest = request != null ? request : PaymentExecutionRequest.empty();
        final PaymentExecutionService.PreparedAttempt attempt = executionService.prepare(tenantId, id, executionRequest);

        final PaymentResult result;
        try {
            result = attempt.provider().execute(attempt.context());
        } catch (ProviderExecutionException ex) {
            log.warn(
                    "Payment provider execution failed: paymentId={}, paymentTransactionId={}, provider={}, failure={}, details={}",
                    attempt.paymentId(), attempt.transactionId(), attempt.provider().provider(), ex.failure(),
                    io.labs64.paymentgateway.exception.SafeExceptionDetails.describe(ex));
            return executionService.recordFailure(attempt, ex.failure());
        } catch (RuntimeException ex) {
            try {
                executionService.releaseExecution(attempt);
            } catch (RuntimeException releaseFailure) {
                ex.addSuppressed(releaseFailure);
            }

            throw ex;
        }

        return executionService.complete(attempt, result);
    }

    private void ensureRecurringAllowed(final PaymentEntity payment) {
        if (!PaymentType.RECURRING.equals(payment.getType())) {
            return;
        }

        final String provider = payment.getPaymentProvider().getProvider();
        final boolean recurringSupported = paymentDefinitionService.findEnabled(provider)
                .map(definition -> definition.isRecurring())
                .orElse(false);

        if (!recurringSupported) {
            throw new ConflictException(msg.recurringNotAllowed(provider));
        }
    }

    private PaymentProviderEntity getActivePaymentProvider(final String tenantId, final UUID paymentProviderId) {
        final PaymentProviderEntity paymentProvider = paymentProviderService.getForUpdate(tenantId, paymentProviderId);

        if (!paymentProvider.isActive()) {
            throw new ConflictException(msg.inactivePaymentProvider(paymentProvider.getProvider()));
        }

        return paymentProvider;
    }
}
