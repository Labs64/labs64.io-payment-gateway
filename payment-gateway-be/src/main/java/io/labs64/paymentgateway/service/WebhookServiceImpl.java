package io.labs64.paymentgateway.service;

import java.util.UUID;

import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderWebhookSupport;
import io.labs64.paymentgateway.psp.spi.VerifiedWebhook;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.labs64.paymentgateway.psp.spi.WebhookRejectionReason;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.exception.SafeExceptionDetails;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Authenticates and durably accepts webhook events before acknowledging the PSP. */
@Service
@RequiredArgsConstructor
@Slf4j
public class WebhookServiceImpl implements WebhookService {
    private final PaymentProviderRegistry providerRegistry;
    private final ProviderCallbackPersistenceService persistenceService;
    private final WebhookEventStore eventStore;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PaymentWebhookResult processWebhook(final WebhookRequest request) {
        final PaymentProvider provider = providerRegistry.getProvider(request.provider());
        if (!(provider instanceof ProviderWebhookSupport webhook)) {
            throw new ValidationException("Payment provider does not support webhooks: " + request.provider());
        }
        log.info("Processing webhook from provider={}", provider.provider());
        final UUID transactionId;
        try {
            transactionId = webhook.extractPaymentTransactionId(request);
        } catch (WebhookRejectedException ex) {
            log.warn("Webhook rejected: provider={}, reason={}", provider.provider(), ex.reason());
            throw ex;
        }
        final ProviderCallbackPersistenceService.PreparedWebhook prepared = persistenceService.prepareWebhook(transactionId, request);
        final VerifiedWebhook verified;
        try {
            verified = webhook.verifyWebhook(prepared.context());
            if (verified == null || verified.eventId() == null || verified.eventId().isBlank()
                    || !transactionId.equals(verified.paymentTransactionId())) {
                throw new WebhookRejectedException(WebhookRejectionReason.TRANSACTION_MISMATCH,
                        "Invalid verified webhook identity.");
            }
        } catch (WebhookRejectedException ex) {
            log.warn("Webhook rejected: provider={}, paymentTransactionId={}, reason={}",
                    provider.provider(), transactionId, ex.reason());
            throw ex;
        } catch (ProviderExecutionException ex) {
            log.warn("Webhook provider execution failed: provider={}, paymentTransactionId={}, failure={}, details={}",
                    provider.provider(), transactionId, ex.failure(), SafeExceptionDetails.describe(ex));
            throw ex;
        }
        if (prepared.completedResult() != null) {
            return prepared.completedResult();
        }
        eventStore.enqueue(transactionId, verified.eventId(), request);
        return null;
    }
}
