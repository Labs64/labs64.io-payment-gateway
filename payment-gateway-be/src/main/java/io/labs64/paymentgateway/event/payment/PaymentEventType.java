package io.labs64.paymentgateway.event.payment;

/** Stable public names of payment events. */
public enum PaymentEventType {
    CREATED("payment.created"),
    FINALIZED("payment.finalized"),
    CLOSED("payment.closed"),
    DUPLICATE_SUCCESS("payment.duplicate_success");

    private final String eventType;

    PaymentEventType(final String eventType) {
        this.eventType = eventType;
    }

    public String eventType() {
        return eventType;
    }
}
