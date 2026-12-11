package io.labs64.paymentgateway.service;

import java.util.UUID;

import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderWebhookSupport;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Routes webhook payloads to providers outside database transactions.
 * The gateway retains ownership of transaction state changes and duplicate handling.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookServiceImpl implements WebhookService {

    private final PaymentProviderRegistry providerRegistry;
    private final ProviderCallbackPersistenceService persistenceService;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PaymentWebhookResult processWebhook(final WebhookRequest request) {
        log.info("Processing webhook from provider={}", request.provider());

        final PaymentProvider paymentProvider = providerRegistry.getProvider(request.provider());
        if (!(paymentProvider instanceof ProviderWebhookSupport webhookSupport)) {
            throw new ValidationException("Payment provider does not support webhooks: " + request.provider());
        }

        final UUID transactionId = webhookSupport.extractPaymentTransactionId(request);
        final ProviderCallbackPersistenceService.PreparedWebhook prepared =
                persistenceService.prepareWebhook(transactionId, request);

        if (prepared.completedResult() != null) {
            log.info("Ignoring webhook for successful payment transaction: provider={}, paymentTransactionId={}",
                    request.provider(), transactionId);

            return prepared.completedResult();
        }

        final PaymentWebhookResult result;
        try {
            result = webhookSupport.handleWebhook(prepared.context());
        } catch (ProviderExecutionException ex) {
            persistenceService.recordFailure(prepared.transaction(), ex.failure());
            throw ex;
        }

        persistenceService.applyResult(prepared.transaction(), result);
        log.info("Webhook processed: provider={}, paymentTransactionId={}, status={}",
                request.provider(), transactionId, result.status());

        return result;
    }
}
