package io.labs64.paymentgateway.service;

import java.time.Duration;

import io.labs64.paymentgateway.config.WorkerShutdown;
import io.labs64.paymentgateway.correlation.CorrelationConstants;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookContext;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.psp.spi.ProviderWebhookSupport;
import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Processes authenticated, durable webhook deliveries outside database transactions. */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookEventWorker {

    private final WebhookEventStore events;
    private final ProviderCallbackPersistenceService persistence;
    private final WebhookEventCompletionService completion;
    private final PaymentProviderRegistry registry;
    private final WorkerShutdown shutdown;

    @Scheduled(fixedDelayString = "${payment-gateway.webhook-worker-delay-ms:1000}")
    public void process() {
        for (int i = 0; i < 20; i++) {
            if (shutdown.isStopping() || Thread.currentThread().isInterrupted()) {
                return;
            }

            MDC.remove(CorrelationConstants.MDC_CORRELATION_ID);
            try {
                final WebhookEventStore.ClaimedEvent event = events.claim();

                if (event == null) {
                    return;
                }

                processEvent(event);
            } finally {
                MDC.remove(CorrelationConstants.MDC_CORRELATION_ID);
            }
        }
    }

    private void processEvent(final WebhookEventStore.ClaimedEvent event) {
        ProviderCallbackPersistenceService.TransactionReference reference = null;
        ProviderCallbackPersistenceService.ProviderCall call = null;

        try {
            ProviderCallbackPersistenceService.PreparedWebhook prepared =
                    persistence.prepareWebhook(event.transactionId(), event.request());
            reference = prepared.transaction();

            if (prepared.completedResult() != null) {
                events.delete(event);
                return;
            }

            call = persistence.beginProviderCall(reference);

            if (call.token() == null) {
                events.retry(event, Duration.ofSeconds(1));
                return;
            }

            // Reload after acquiring the payment lease, excluding our own in-progress marker.
            prepared = persistence.prepareWebhook(event.transactionId(), event.request());

            if (prepared.completedResult() != null) {
                persistence.releaseProviderCall(reference, call);
                events.delete(event);
                return;
            }

            final PaymentWebhookContext old = prepared.context();
            final PaymentTransaction tx = old.transaction();
            final PaymentWebhookContext context = new PaymentWebhookContext(new PaymentTransaction(tx.id(), tx.status(),
                    tx.pspData(), call.previouslyUncertain()), old.provider(), old.request());
            final PaymentProvider provider = registry.getProvider(event.request().provider());

            if (!(provider instanceof ProviderWebhookSupport webhook)) {
                throw new IllegalStateException("Provider no longer supports webhooks");
            }

            final PaymentWebhookResult result = webhook.handleWebhook(context);
            completion.complete(event, reference, call, result);
        } catch (ProviderExecutionException ex) {
            if (reference != null && call != null && call.token() != null
                    && ex.failure() == ProviderExecutionFailure.RECONCILIATION_REQUIRED) {
                completion.reconciliationRequired(event, reference, call);
            } else {
                abandonAndRetry(event, reference, call);
            }
        } catch (WebhookRejectedException ex) {
            log.warn("Verified webhook rejected by provider; eventId={}", event.id());
            if (reference != null && call != null && call.token() != null) {
                completion.rejected(event, reference, call);
            } else {
                events.retry(event, retryDelay(event));
            }
        } catch (ProviderValidationException ex) {
            if (reference != null && call != null && call.token() != null) {
                persistence.failProviderCall(reference, call, null, true);
            }
            events.retry(event, retryDelay(event));
        } catch (RuntimeException ex) {
            log.warn("Webhook processing failed; eventId={}, errorType={}", event.id(), ex.getClass().getSimpleName());
            abandonAndRetry(event, reference, call);
        }
    }

    private static Duration retryDelay(final WebhookEventStore.ClaimedEvent event) {
        if (event.attemptCount() >= 10) {
            log.warn("Webhook remains unprocessed; eventId={}, attempts={}", event.id(), event.attemptCount());
        }

        return Duration.ofSeconds(Math.min(300, 1L << Math.min(8, Math.max(0, event.attemptCount()))));
    }

    private void abandonAndRetry(WebhookEventStore.ClaimedEvent event,
            ProviderCallbackPersistenceService.TransactionReference reference,
            ProviderCallbackPersistenceService.ProviderCall call) {
        try {
            if (reference != null && call != null && call.token() != null) {
                persistence.failProviderCall(reference, call, null, false);
            }
        } finally {
            events.retry(event, retryDelay(event));
        }
    }
}
