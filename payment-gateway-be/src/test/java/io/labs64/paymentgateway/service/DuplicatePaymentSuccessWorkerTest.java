package io.labs64.paymentgateway.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import javax.net.ssl.SSLHandshakeException;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.labs64.auditflow.client.exception.AuditFlowException;
import io.labs64.auditflow.model.AuditEvent;
import io.labs64.paymentgateway.config.WorkerShutdown;
import io.labs64.paymentgateway.correlation.CorrelationContextHolder;
import io.labs64.paymentgateway.integration.auditflow.AuditFlowPublisher;
import io.labs64.paymentgateway.repository.DuplicatePaymentSuccessOutboxRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DuplicatePaymentSuccessWorkerTest {
    @Mock
    private DuplicatePaymentSuccessOutboxRepository incidents;

    @Mock
    private ObjectProvider<AuditFlowPublisher> publishers;

    @Mock
    private AuditFlowPublisher publisher;

    private final WorkerShutdown shutdown = new WorkerShutdown();

    @Test
    void publishesStableEventAndCompletesDelivery() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident, null);
        when(publishers.getIfAvailable()).thenReturn(publisher);

        worker().process();

        final ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(publisher).publish(event.capture());
        assertThat(event.getValue().getEventId()).isEqualTo(incident.id());
        assertThat(event.getValue().getEventType()).isEqualTo("payment.duplicate_success");
        assertThat(event.getValue().getTenantId()).isEqualTo(incident.tenantId());
        assertThat(event.getValue().getCorrelationId()).isEqualTo(incident.correlationId());
        assertThat(event.getValue().getExtra()).containsEntry("paymentId", incident.paymentId().toString())
                .containsEntry("firstTransactionId", incident.firstTransactionId().toString())
                .containsEntry("duplicateTransactionId", incident.duplicateTransactionId().toString());
        verify(incidents).complete(incident);
    }

    @Test
    void logsAndCompletesWhenAuditFlowIsDisabled() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident, null);
        when(publishers.getIfAvailable()).thenReturn(null);

        worker().process();

        verify(incidents).complete(incident);
        verify(publisher, never()).publish(any());
    }

    @Test
    void disabledAuditFlowLogsCorrelationAndClearsContext() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        final Logger logger = (Logger) LoggerFactory.getLogger(DuplicatePaymentSuccessWorker.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
            @Override
            protected void append(final ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        appender.start();
        logger.addAppender(appender);
        when(incidents.claim()).thenReturn(incident, null);
        when(publishers.getIfAvailable()).thenReturn(null);

        try {
            worker().process();

            assertThat(appender.list).anySatisfy(event ->
                    assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", incident.correlationId()));
            assertThat(CorrelationContextHolder.get()).isEmpty();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            CorrelationContextHolder.clear();
        }
    }

    @Test
    void retriesDeliveryFailureWithoutCompleting() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident, null);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        doThrow(new IllegalStateException("unavailable")).when(publisher).publish(any());

        worker().process();

        verify(incidents).retry(eq(incident), any());
        verify(incidents, never()).complete(incident);
    }

    @Test
    void successfulPublishFollowedByCompletionFailureDoesNotSpendRetryBudget() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        doThrow(new IllegalStateException("database unavailable")).when(incidents).complete(incident);

        worker().process();

        verify(publisher).publish(any());
        verify(incidents, never()).retry(any(), any());
        assertThat(CorrelationContextHolder.get()).isEmpty();
    }

    @Test
    void retryPersistenceFailureLeavesRecoveryToLeaseExpiry() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        doThrow(new IllegalStateException("delivery unavailable")).when(publisher).publish(any());
        when(incidents.retry(eq(incident), any())).thenThrow(new IllegalStateException("database unavailable"));

        worker().process();

        verify(incidents, never()).complete(any());
        verify(incidents).claim();
        assertThat(CorrelationContextHolder.get()).isEmpty();
    }

    @Test
    void retryBackoffIsCappedAtFiveMinutes() {
        final DuplicatePaymentSuccessOutboxRepository.Incident original = incident();
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = new DuplicatePaymentSuccessOutboxRepository.Incident(
                original.id(), original.token(), original.tenantId(), original.paymentId(), original.firstTransactionId(),
                original.duplicateTransactionId(), original.correlationId(), original.createdAt(), 20);
        when(incidents.claim()).thenReturn(incident, null);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        doThrow(new IllegalStateException("unavailable")).when(publisher).publish(any());

        worker().process();

        verify(incidents).retry(incident, Duration.ofMinutes(5));
    }

    @Test
    void deliveryErrorLogsCauseTypeWithoutExceptionMessages() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        final Logger logger = (Logger) LoggerFactory.getLogger(DuplicatePaymentSuccessWorker.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        when(incidents.claim()).thenReturn(incident);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        doThrow(new AuditFlowException("sensitive-message", new SSLHandshakeException("sensitive-certificate")))
                .when(publisher).publish(any());

        try {
            worker().process();

            assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("causeType=SSLHandshakeException")
                    .doesNotContain("sensitive-message", "sensitive-certificate"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void finishesCurrentDeliveryButDoesNotClaimAnotherAfterShutdown() {
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = incident();
        when(incidents.claim()).thenReturn(incident);
        when(publishers.getIfAvailable()).thenReturn(publisher);
        when(publisher.publish(any())).thenAnswer(invocation -> {
            final AuditEvent event = invocation.getArgument(0);
            assertThat(event.getEventId()).isEqualTo(incident.id());
            shutdown.onContextClosed();
            return null;
        });

        worker().process();

        verify(incidents).complete(incident);
        verify(incidents).claim();
    }

    private DuplicatePaymentSuccessWorker worker() {
        return new DuplicatePaymentSuccessWorker(incidents, publishers, "payment-gateway", shutdown);
    }

    private DuplicatePaymentSuccessOutboxRepository.Incident incident() {
        return new DuplicatePaymentSuccessOutboxRepository.Incident(UUID.randomUUID(), UUID.randomUUID(), "tenant",
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "correlation-1", OffsetDateTime.now(ZoneOffset.UTC), 1);
    }
}
