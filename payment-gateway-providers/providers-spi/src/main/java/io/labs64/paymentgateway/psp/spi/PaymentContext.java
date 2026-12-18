package io.labs64.paymentgateway.psp.spi;

public record PaymentContext(
        Payment payment,
        PaymentTransaction transaction,
        ProviderConfig provider,
        PaymentExecutionRequest request,
        ProviderCheckout checkout,
        PaymentNextAction nextAction,
        boolean continuation) {

    public PaymentContext(final Payment payment, final PaymentTransaction transaction,
            final ProviderConfig provider, final PaymentExecutionRequest request,
            final ProviderCheckout checkout, final PaymentNextAction nextAction) {
        this(payment, transaction, provider, request, checkout, nextAction, false);
    }

    public PaymentContext(final Payment payment, final PaymentTransaction transaction,
            final ProviderConfig provider, final PaymentExecutionRequest request, final ProviderCheckout checkout) {
        this(payment, transaction, provider, request, checkout, null);
    }

    public PaymentContext(
            final Payment payment,
            final PaymentTransaction transaction,
            final ProviderConfig provider) {
        this(payment, transaction, provider, PaymentExecutionRequest.empty(), null);
    }
}
