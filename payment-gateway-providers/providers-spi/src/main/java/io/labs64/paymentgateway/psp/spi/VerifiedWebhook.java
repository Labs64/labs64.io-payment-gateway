package io.labs64.paymentgateway.psp.spi;

import java.util.UUID;

/** Identity extracted from an authenticated provider event. */
public record VerifiedWebhook(String eventId, UUID paymentTransactionId) { }
