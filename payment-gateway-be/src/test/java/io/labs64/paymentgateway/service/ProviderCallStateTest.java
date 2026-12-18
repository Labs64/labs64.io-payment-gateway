package io.labs64.paymentgateway.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.repository.CheckoutSessionRepository;
import io.labs64.paymentgateway.repository.CorrelationTraceRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProviderCallStateTest {
    @Test
    void abandonedCallRemainsUncertainAfterLeaseExpires() {
        final String tenant = "tenant-a";
        final PaymentEntity payment = PaymentEntity.builder().id(UUID.randomUUID()).tenantId(tenant).build();
        final PaymentTransactionEntity tx = PaymentTransactionEntity.builder().id(UUID.randomUUID())
                .tenantId(tenant).status(PaymentTransactionStatus.PENDING).version(0L).build();
        tx.setPayment(payment);
        final PaymentRepository payments = mock(PaymentRepository.class);
        final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
        final ProviderCallbackPersistenceService service = new ProviderCallbackPersistenceService(mock(CheckoutSessionRepository.class), transactions,
                mock(CorrelationTraceRepository.class), mock(PaymentContextMapper.class),
                mock(PaymentTransactionService.class), payments);
        final ProviderCallbackPersistenceService.TransactionReference ref = new ProviderCallbackPersistenceService.TransactionReference(tenant, payment.getId(), tx.getId());
        final Instant now = Instant.parse("2026-12-10T12:00:00Z");
        when(payments.findByIdAndTenantIdForUpdate(payment.getId(), tenant)).thenReturn(Optional.of(payment));
        when(transactions.findByIdAndTenantIdForUpdate(tx.getId(), tenant)).thenReturn(Optional.of(tx));
        when(payments.executionTime()).thenReturn(now);

        final ProviderCallbackPersistenceService.ProviderCall first = service.beginProviderCall(ref);
        assertThat(first.previouslyUncertain()).isFalse();
        assertThat(tx.isProviderCallInProgress()).isTrue();
        payment.setLeaseExpiresAt(OffsetDateTime.ofInstant(now.minusSeconds(1), ZoneOffset.UTC));
        final ProviderCallbackPersistenceService.ProviderCall resumed = service.beginProviderCall(ref);
        assertThat(resumed.previouslyUncertain()).isTrue();
        assertThat(resumed.token()).isNotEqualTo(first.token());
    }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pendingResultOnlyClearsPreviousUncertaintyWhenAdapterResolvedIt(final boolean resolved) {
        final String tenant = "tenant-a";
        final UUID token = UUID.randomUUID();
        final PaymentEntity payment = PaymentEntity.builder().id(UUID.randomUUID()).tenantId(tenant)
                .leaseToken(token).build();
        final PaymentTransactionEntity tx = PaymentTransactionEntity.builder().id(UUID.randomUUID())
                .tenantId(tenant).status(PaymentTransactionStatus.PENDING).version(1L)
                .providerCallInProgress(true).build();
        tx.setPayment(payment);
        final PaymentRepository payments = mock(PaymentRepository.class);
        final PaymentTransactionRepository transactions = mock(PaymentTransactionRepository.class);
        final PaymentTransactionService transition = mock(PaymentTransactionService.class);
        final ProviderCallbackPersistenceService service = new ProviderCallbackPersistenceService(mock(CheckoutSessionRepository.class), transactions,
                mock(CorrelationTraceRepository.class), mock(PaymentContextMapper.class), transition, payments);
        final ProviderCallbackPersistenceService.TransactionReference ref = new ProviderCallbackPersistenceService.TransactionReference(tenant, payment.getId(), tx.getId());
        final ProviderCallbackPersistenceService.ProviderCall call = new ProviderCallbackPersistenceService.ProviderCall(token, 1L, true, true);
        final PaymentWebhookResult result = new PaymentWebhookResult("paypal",
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, Map.of(), null, resolved);
        when(payments.findByIdAndTenantIdForUpdate(payment.getId(), tenant)).thenReturn(Optional.of(payment));
        when(transactions.findByIdAndTenantId(tx.getId(), tenant)).thenReturn(Optional.of(tx));
        when(transition.applyExecutionResult(tx, result, 1L)).thenReturn(new PaymentTransitionOutcome(tx, true));

        assertThat(service.finishProviderCall(ref, call, result)).isTrue();
        assertThat(tx.isProviderCallInProgress()).isEqualTo(!resolved);
        assertThat(payment.getLeaseToken()).isNull();
    }

}
