package io.labs64.paymentgateway.psp.spi;

import java.util.Map;

public record PaymentResult(String provider, PaymentTransactionStatus status, Map<String, Object> pspData,
        StatusDetails statusDetails, PaymentNextAction nextAction, boolean reconciliationResolved) implements ProviderResult {
    public PaymentResult(String provider, PaymentTransactionStatus status, Map<String, Object> pspData,
            StatusDetails statusDetails, PaymentNextAction nextAction) {
        this(provider, status, pspData, statusDetails, nextAction, false);
    }
}
