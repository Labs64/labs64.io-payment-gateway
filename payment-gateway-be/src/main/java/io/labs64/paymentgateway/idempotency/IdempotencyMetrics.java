package io.labs64.paymentgateway.idempotency;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class IdempotencyMetrics {
    private final Counter unknownOutcomes;
    private final Counter storeFailures;
    private final Counter lostRecords;

    public IdempotencyMetrics(final MeterRegistry registry) {
        unknownOutcomes = registry.counter("payment_gateway.idempotency.outcome_unknown");
        storeFailures = registry.counter("payment_gateway.idempotency.store_failure");
        lostRecords = registry.counter("payment_gateway.idempotency.record_lost");
    }

    public void outcomeUnknown() { unknownOutcomes.increment(); }
    public void storeFailure() { storeFailures.increment(); }
    public void recordLost() { lostRecords.increment(); }
}
