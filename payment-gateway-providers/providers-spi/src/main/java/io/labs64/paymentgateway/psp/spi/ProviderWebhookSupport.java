package io.labs64.paymentgateway.psp.spi;

import java.util.UUID;

/**
 * Optional capability for payment providers that support PSP webhooks.
 */
public interface ProviderWebhookSupport {

    /**
     * Extracts the gateway transaction identifier from a provider-specific webhook payload.
     * <p>
     * This step exists only so the gateway can restore the provider configuration needed by
     * {@link #verifyWebhook(PaymentWebhookContext)}. Implementations must not treat the
     * payload as authenticated at this stage and must not perform side effects.
     */
    UUID extractPaymentTransactionId(WebhookRequest request);

    /** Verify authenticity and transaction identity without performing payment side effects.
     * This method must throw WebhookRejectedException when verification fails. */
    VerifiedWebhook verifyWebhook(PaymentWebhookContext context);

    /**
     * Handles a webhook that the gateway has already verified using {@link #verifyWebhook}.
     * <p>
     * Implementations that reject the webhook must throw {@link WebhookRejectedException}; a
     * rejected webhook is a transport/security failure and must never be represented as a failed
     * payment result. Reject only before a payment side effect could have occurred; otherwise
     * report an execution failure so the gateway preserves the uncertain outcome.
     */
    PaymentWebhookResult handleWebhook(PaymentWebhookContext context);
}
