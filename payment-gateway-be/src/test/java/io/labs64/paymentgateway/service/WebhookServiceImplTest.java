package io.labs64.paymentgateway.service;

import java.util.Map;
import java.util.UUID;

import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookContext;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderWebhookSupport;
import io.labs64.paymentgateway.psp.spi.VerifiedWebhook;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookServiceImplTest {
    @Mock PaymentProviderRegistry registry;
    @Mock ProviderCallbackPersistenceService persistence;
    @Mock WebhookEventStore events;
    @Mock WebhookProvider provider;

    @Test
    void verifiesBeforeSavingAndDoesNotProcessInRequest() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        PaymentWebhookContext context = new PaymentWebhookContext(new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference("tenant", UUID.randomUUID(), id);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.extractPaymentTransactionId(request)).thenReturn(id);
        when(persistence.prepareWebhook(id, request)).thenReturn(
                new ProviderCallbackPersistenceService.PreparedWebhook(reference, context, null));
        when(provider.verifyWebhook(context)).thenReturn(new VerifiedWebhook("event-1", id));
        new WebhookServiceImpl(registry, persistence, events).processWebhook(request);
        InOrder order = Mockito.inOrder(provider, events);
        order.verify(provider).verifyWebhook(context);
        order.verify(events).enqueue(id, "event-1", request);
        verify(provider, never()).handleWebhook(any());
    }

    @Test
    void rejectsVerifiedEventForDifferentTransaction() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        PaymentWebhookContext context = new PaymentWebhookContext(new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference("tenant", UUID.randomUUID(), id);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.extractPaymentTransactionId(request)).thenReturn(id);
        when(persistence.prepareWebhook(id, request)).thenReturn(
                new ProviderCallbackPersistenceService.PreparedWebhook(reference, context, null));
        when(provider.verifyWebhook(context)).thenReturn(new VerifiedWebhook("event-1", UUID.randomUUID()));
        assertThatThrownBy(() -> new WebhookServiceImpl(registry, persistence, events).processWebhook(request))
                .isInstanceOf(WebhookRejectedException.class);
        verify(events, never()).enqueue(any(), any(), any());
    }

    @Test
    void invalidSignatureIsNotEnqueued() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        PaymentWebhookContext context = new PaymentWebhookContext(new PaymentTransaction(id, PaymentTransactionStatus.PENDING), null, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference("tenant", UUID.randomUUID(), id);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.extractPaymentTransactionId(request)).thenReturn(id);
        when(persistence.prepareWebhook(id, request)).thenReturn(
                new ProviderCallbackPersistenceService.PreparedWebhook(reference, context, null));
        when(provider.verifyWebhook(context)).thenThrow(new WebhookRejectedException("invalid signature"));
        assertThatThrownBy(() -> new WebhookServiceImpl(registry, persistence, events).processWebhook(request))
                .isInstanceOf(WebhookRejectedException.class);
        verify(events, never()).enqueue(any(), any(), any());
    }

    @Test
    void successfulTransactionStillRequiresAuthenticWebhook() {
        UUID id = UUID.randomUUID();
        WebhookRequest request = new WebhookRequest("paypal", "{}", Map.of(), Map.of());
        PaymentWebhookContext context = new PaymentWebhookContext(new PaymentTransaction(id, PaymentTransactionStatus.SUCCESS), null, request);
        ProviderCallbackPersistenceService.TransactionReference reference = new ProviderCallbackPersistenceService.TransactionReference("tenant", UUID.randomUUID(), id);
        PaymentWebhookResult completed = new PaymentWebhookResult("paypal",
                PaymentTransactionStatus.SUCCESS, Map.of(), null);
        when(registry.getProvider("paypal")).thenReturn(provider);
        when(provider.extractPaymentTransactionId(request)).thenReturn(id);
        when(persistence.prepareWebhook(id, request)).thenReturn(
                new ProviderCallbackPersistenceService.PreparedWebhook(reference, context, completed));
        when(provider.verifyWebhook(context)).thenThrow(new WebhookRejectedException("invalid signature"));
        assertThatThrownBy(() -> new WebhookServiceImpl(registry, persistence, events).processWebhook(request))
                .isInstanceOf(WebhookRejectedException.class);
        verify(events, never()).enqueue(any(), any(), any());
    }

    interface WebhookProvider extends PaymentProvider, ProviderWebhookSupport { }
}
