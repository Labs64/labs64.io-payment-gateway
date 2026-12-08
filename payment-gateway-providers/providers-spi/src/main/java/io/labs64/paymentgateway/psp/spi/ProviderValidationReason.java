package io.labs64.paymentgateway.psp.spi;

/** Safe, bounded diagnostic category; never includes provider input. */
public enum ProviderValidationReason {
    UNSPECIFIED,
    CONFIG_INVALID,
    CHECKOUT_INVALID,
    CHECKOUT_MISMATCH,
    CHECKOUT_STATE_INVALID,
    PAYMENT_INVALID
}
