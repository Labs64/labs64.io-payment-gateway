package io.labs64.paymentgateway.service;

import java.time.Duration;

import io.labs64.auditflow.client.AuditEvents;
import io.labs64.auditflow.client.exception.AuditFlowException;
import io.labs64.auditflow.model.AuditEvent;
import io.labs64.paymentgateway.config.WorkerShutdown;
import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.event.payment.PaymentEventType;
import io.labs64.paymentgateway.integration.auditflow.AuditFlowPublisher;
import io.labs64.paymentgateway.repository.DuplicatePaymentSuccessOutboxRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Delivers payment incidents without holding a database transaction during HTTP calls. */
@Slf4j
@Component
public class DuplicatePaymentSuccessWorker {
    private final DuplicatePaymentSuccessOutboxRepository incidents;
    private final ObjectProvider<AuditFlowPublisher> publishers;
    private final String sourceSystem;
    private final WorkerShutdown shutdown;

    public DuplicatePaymentSuccessWorker(final DuplicatePaymentSuccessOutboxRepository incidents,
            final ObjectProvider<AuditFlowPublisher> publishers,
            @Value("${labs64.auditflow.source-system:${spring.application.name}}") final String sourceSystem,
            final WorkerShutdown shutdown) {
        this.incidents = incidents;
        this.publishers = publishers;
        this.sourceSystem = sourceSystem;
        this.shutdown = shutdown;
    }

    @Scheduled(fixedDelayString = "${payment-gateway.incident-worker-delay-ms:1000}")
    public void process() {
        for (int i = 0; i < 20; i++) {
            if (shutdown.isStopping() || Thread.currentThread().isInterrupted()) {
                return;
            }
            final DuplicatePaymentSuccessOutboxRepository.Incident incident = incidents.claim();
            if (incident == null) {
                return;
            }
            if (!deliver(incident)) {
                return;
            }
        }
    }

    private boolean deliver(final DuplicatePaymentSuccessOutboxRepository.Incident incident) {
        CorrelationContextHolder.set(incident.correlationId());
        try {
            if (!publish(incident)) {
                return false;
            }
            try {
                incidents.complete(incident);
                return true;
            } catch (RuntimeException exception) {
                log.error("Payment incident completion failed; delivery may be repeated after lease expiry | eventId={}, tenantId={}, paymentId={}, errorType={}, causeType={}",
                        incident.id(), incident.tenantId(), incident.paymentId(), exception.getClass().getSimpleName(), causeType(exception));
                return false;
            }
        } finally {
            CorrelationContextHolder.clear();
        }
    }

    private boolean publish(final DuplicatePaymentSuccessOutboxRepository.Incident incident) {
        try {
            final AuditFlowPublisher publisher = publishers.getIfAvailable();
            if (publisher == null) {
                log.error("Multiple successful transactions for one-time payment | eventId={}, tenantId={}, paymentId={}, firstTransactionId={}, duplicateTransactionId={}",
                        incident.id(), incident.tenantId(), incident.paymentId(),
                        incident.firstTransactionId(), incident.duplicateTransactionId());
            } else {
                final AuditEvent event = AuditEvents.builder(PaymentEventType.DUPLICATE_SUCCESS.eventType())
                        .eventId(incident.id())
                        .eventTime(incident.createdAt())
                        .sourceSystem(sourceSystem)
                        .tenantId(incident.tenantId())
                        .correlationId(incident.correlationId())
                        .extra("eventVersion", 1)
                        .extra("paymentId", incident.paymentId().toString())
                        .extra("firstTransactionId", incident.firstTransactionId().toString())
                        .extra("duplicateTransactionId", incident.duplicateTransactionId().toString())
                        .build();
                publisher.publish(event);
            }
            return true;
        } catch (RuntimeException exception) {
            final int status = exception instanceof AuditFlowException auditException ? auditException.statusCode() : -1;
            log.error("Payment incident delivery failed | eventId={}, tenantId={}, paymentId={}, firstTransactionId={}, duplicateTransactionId={}, attempts={}, errorType={}, causeType={}, httpStatus={}",
                    incident.id(), incident.tenantId(), incident.paymentId(), incident.firstTransactionId(),
                    incident.duplicateTransactionId(), incident.attemptCount(), exception.getClass().getSimpleName(), causeType(exception), status);
            final long seconds = Math.min(300, 1L << Math.min(9, Math.max(0, incident.attemptCount())));
            try {
                final boolean recorded = incidents.retry(incident, Duration.ofSeconds(seconds));
                if (recorded && incidents.retryLimitReached(incident.attemptCount())) {
                    log.error("Payment incident delivery paused after retry limit | eventId={}, tenantId={}, paymentId={}, attempts={}",
                            incident.id(), incident.tenantId(), incident.paymentId(), incident.attemptCount());
                }
            } catch (RuntimeException retryException) {
                log.error("Failed to record payment incident retry; lease expiry allows recovery | eventId={}, tenantId={}, paymentId={}, errorType={}, causeType={}",
                        incident.id(), incident.tenantId(), incident.paymentId(), retryException.getClass().getSimpleName(), causeType(retryException));
            }
            return false;
        }
    }

    private static String causeType(final Throwable exception) {
        return exception.getCause() == null ? "none" : exception.getCause().getClass().getSimpleName();
    }
}
