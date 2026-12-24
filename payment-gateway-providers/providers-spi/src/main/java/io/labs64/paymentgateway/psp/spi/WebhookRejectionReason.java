package io.labs64.paymentgateway.psp.spi;

/** Safe, bounded diagnostic category; never includes provider input. */
public enum WebhookRejectionReason {
    UNSPECIFIED,
    CONFIG_INVALID,
    PAYLOAD_INVALID,
    HEADER_MISSING,
    SIGNATURE_MISSING,
    SIGNATURE_INVALID,
    TRANSACTION_MISMATCH,
    EVENT_UNSUPPORTED,
    VERIFICATION_UNAVAILABLE,
    VERIFICATION_REQUEST_REJECTED,
    VERIFICATION_AUTHENTICATION_FAILED,
    VERIFICATION_RESPONSE_INVALID
}
