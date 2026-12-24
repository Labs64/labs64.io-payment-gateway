package io.labs64.paymentgateway.psp.spi;

import java.util.Map;
import java.util.UUID;

/**
 * Provider-facing attempt snapshot. When reconciliationRequired is true, an earlier
 * provider call may still be running or may have completed without a saved result.
 * The adapter may perform safe lookups and return confirmed results, but must not
 * repeat a side effect unless it can establish that doing so is safe. Otherwise it
 * must throw ProviderExecutionException with RECONCILIATION_REQUIRED.
 */
public record PaymentTransaction(
        UUID id,
        PaymentTransactionStatus status,
        Map<String, Object> pspData,
        boolean reconciliationRequired) {

    public PaymentTransaction(final UUID id, final PaymentTransactionStatus status, final Map<String, Object> pspData) {
        this(id, status, pspData, false);
    }

    public PaymentTransaction(final UUID id, final PaymentTransactionStatus status) {
        this(id, status, Map.of(), false);
    }

}
