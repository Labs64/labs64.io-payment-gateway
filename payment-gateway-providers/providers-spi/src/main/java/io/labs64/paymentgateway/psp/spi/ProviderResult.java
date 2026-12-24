package io.labs64.paymentgateway.psp.spi;

import java.util.Map;

/**
 * Common provider result data that the gateway applies to a payment transaction.
 */
public interface ProviderResult {

    String provider();

    PaymentTransactionStatus status();

    /**
     * Complete current provider-data snapshot, replacing the previously saved value.
     * Adapters preserve identifiers needed for continuation when a PSP response omits
     * them; stale error/status fields must not be copied into a new outcome.
     */
    Map<String, Object> pspData();

    StatusDetails statusDetails();

    /** True only when the adapter has established that earlier uncertainty is resolved. */
    default boolean reconciliationResolved() { return false; }
}
