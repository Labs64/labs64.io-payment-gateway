package io.labs64.paymentgateway.service;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import io.labs64.paymentgateway.config.WorkerShutdown;
import io.labs64.paymentgateway.correlation.CorrelationConstants;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookContext;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderWebhookSupport;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookEventWorkerTest {
    @Mock
    WebhookEventStore events;

    @Mock
    ProviderCallbackPersistenceService persistence;

    @Mock
    WebhookEventCompletionService completion;

    @Mock
    PaymentProviderRegistry registry;

    @Mock
    WebhookProvider provider;

    private final WorkerShutdown shutdown = new WorkerShutdown();

    @Test
    void busyPaymentIsRetriedWithoutCallingAdapter() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        WebhookEventStore.ClaimedEvent event = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(), UUID.randomUUID(),
                id, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference(
                "tenant", UUID.randomUUID(), id);
        PaymentWebhookContext context = new PaymentWebhookContext(
                new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        when(events.claim()).thenReturn(event, null);
        when(persistence.prepareWebhook(id, request)).thenReturn(
                new ProviderCallbackPersistenceService.PreparedWebhook(reference, context, null));
        when(persistence.beginProviderCall(reference)).thenReturn(
                new ProviderCallbackPersistenceService.ProviderCall(null, 1L, true, true));
        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();
        verify(events).retry(event, Duration.ofSeconds(1));
        verify(provider, never()).handleWebhook(any());
        verify(persistence, never()).failProviderCall(any(), any(), any(), ArgumentMatchers.anyBoolean());
    }

    @Test
    void handlesSuccessfulEventAfterObtainingPaymentLease() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        WebhookEventStore.ClaimedEvent event = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(), UUID.randomUUID(),
                id, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference(
                "tenant", UUID.randomUUID(), id);
        PaymentWebhookContext context = new PaymentWebhookContext(
                new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        ProviderCallbackPersistenceService.PreparedWebhook prepared = new ProviderCallbackPersistenceService.PreparedWebhook(
                reference, context, null);
        ProviderCallbackPersistenceService.ProviderCall call = new ProviderCallbackPersistenceService.ProviderCall(
                UUID.randomUUID(), 1L, false, false);
        PaymentWebhookResult result = new PaymentWebhookResult("paypal",
                PaymentTransactionStatus.SUCCESS, Map.of("captureId", "capture-1"), null);
        when(events.claim()).thenReturn(event, null);
        when(persistence.prepareWebhook(id, request)).thenReturn(prepared);
        when(persistence.beginProviderCall(reference)).thenReturn(call);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.handleWebhook(any())).thenReturn(result);
        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();
        InOrder order = Mockito.inOrder(persistence, provider, completion);
        order.verify(persistence).beginProviderCall(reference);
        order.verify(persistence).prepareWebhook(id, request);
        order.verify(provider).handleWebhook(any());
        order.verify(completion).complete(event, reference, call, result);
    }

    @Test
    void rejectedEventReleasesLeaseAndIsAcknowledgedWithoutRetry() {
        final UUID id = UUID.randomUUID();
        final WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        final WebhookEventStore.ClaimedEvent event = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(),
                UUID.randomUUID(), id, request);
        final ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference(
                "tenant", UUID.randomUUID(), id);
        final PaymentWebhookContext context = new PaymentWebhookContext(
                new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        final ProviderCallbackPersistenceService.PreparedWebhook prepared = new ProviderCallbackPersistenceService.PreparedWebhook(
                reference, context, null);
        final ProviderCallbackPersistenceService.ProviderCall call = new ProviderCallbackPersistenceService.ProviderCall(
                UUID.randomUUID(), 1L, false, false);
        when(events.claim()).thenReturn(event, null);
        when(persistence.prepareWebhook(id, request)).thenReturn(prepared);
        when(persistence.beginProviderCall(reference)).thenReturn(call);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.handleWebhook(any())).thenThrow(new WebhookRejectedException("unsupported"));

        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();
        verify(completion).rejected(event, reference, call);
        verify(events, never()).retry(any(), any());
    }

    @Test
    void uncertainProviderOutcomeIsRecordedInsteadOfRetried() {
        final UUID id = UUID.randomUUID();
        final WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        final WebhookEventStore.ClaimedEvent event = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(),
                UUID.randomUUID(), id, request);
        final ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference(
                "tenant", UUID.randomUUID(), id);
        final PaymentWebhookContext context = new PaymentWebhookContext(
                new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        final ProviderCallbackPersistenceService.PreparedWebhook prepared = new ProviderCallbackPersistenceService.PreparedWebhook(
                reference, context, null);
        final ProviderCallbackPersistenceService.ProviderCall call = new ProviderCallbackPersistenceService.ProviderCall(
                UUID.randomUUID(), 1L, false, false);
        when(events.claim()).thenReturn(event, null);
        when(persistence.prepareWebhook(id, request)).thenReturn(prepared);
        when(persistence.beginProviderCall(reference)).thenReturn(call);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.handleWebhook(any())).thenThrow(new ProviderExecutionException(
                ProviderExecutionFailure.RECONCILIATION_REQUIRED, "unknown"));

        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();
        verify(completion).reconciliationRequired(event, reference, call);
        verify(events, never()).retry(any(), any());
    }

    @Test
    void correlationIdIsClearedBetweenEvents() {
        final String key = CorrelationConstants.MDC_CORRELATION_ID;
        final UUID first = UUID.randomUUID();
        final UUID second = UUID.randomUUID();
        final WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        final WebhookEventStore.ClaimedEvent event1 = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(),
                UUID.randomUUID(), first, request);
        final WebhookEventStore.ClaimedEvent event2 = new WebhookEventStore.ClaimedEvent(UUID.randomUUID(),
                UUID.randomUUID(), second, request);
        final PaymentWebhookResult completed = new PaymentWebhookResult("paypal",
                PaymentTransactionStatus.SUCCESS, Map.of(), null);
        when(events.claim()).thenReturn(event1, event2, null);
        when(persistence.prepareWebhook(first, request)).thenAnswer(invocation -> {
            MDC.put(key, "first-correlation");
            return new ProviderCallbackPersistenceService.PreparedWebhook(null, null, completed);
        });
        when(persistence.prepareWebhook(second, request)).thenAnswer(invocation -> {
            Assertions.assertThat(MDC.get(key)).isNull();
            return new ProviderCallbackPersistenceService.PreparedWebhook(null, null, completed);
        });
        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();
        Assertions.assertThat(MDC.get(key)).isNull();
    }

    @Test
    void finishesClaimedEventButDoesNotClaimAnotherAfterShutdown() {
        final UUID id = UUID.randomUUID();
        final WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        final WebhookEventStore.ClaimedEvent event = new WebhookEventStore.ClaimedEvent(
                UUID.randomUUID(), UUID.randomUUID(), id, request);
        final PaymentWebhookResult completed = new PaymentWebhookResult("paypal",
                PaymentTransactionStatus.SUCCESS, Map.of(), null);
        when(events.claim()).thenReturn(event);
        when(persistence.prepareWebhook(id, request)).thenAnswer(invocation -> {
            shutdown.onContextClosed();
            return new ProviderCallbackPersistenceService.PreparedWebhook(null, null, completed);
        });

        new WebhookEventWorker(events, persistence, completion, registry, shutdown).process();

        verify(events).delete(event);
        verify(events).claim();
    }

    interface WebhookProvider extends PaymentProvider, ProviderWebhookSupport {
    }
}
