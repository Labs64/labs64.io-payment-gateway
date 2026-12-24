package io.labs64.paymentgateway.service;

import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Commits the payment transition and acknowledgement together. */
@Service
@RequiredArgsConstructor
public class WebhookEventCompletionService {

    private final ProviderCallbackPersistenceService persistence;
    private final WebhookEventStore events;

    @Transactional
    public void complete(WebhookEventStore.ClaimedEvent event,
            ProviderCallbackPersistenceService.TransactionReference reference,
            ProviderCallbackPersistenceService.ProviderCall call, ProviderResult result) {
        if (persistence.finishProviderCall(reference, call, result)) {
            events.delete(event);
        }
    }

    @Transactional
    public void reconciliationRequired(WebhookEventStore.ClaimedEvent event,
            ProviderCallbackPersistenceService.TransactionReference reference,
            ProviderCallbackPersistenceService.ProviderCall call) {
        if (persistence.failProviderCall(reference, call, ProviderExecutionFailure.RECONCILIATION_REQUIRED, false)) {
            events.delete(event);
        }
    }

    @Transactional
    public void rejected(WebhookEventStore.ClaimedEvent event,
            ProviderCallbackPersistenceService.TransactionReference reference,
            ProviderCallbackPersistenceService.ProviderCall call) {
        if (persistence.failProviderCall(reference, call, null, true)) {
            events.delete(event);
        }
    }

}
