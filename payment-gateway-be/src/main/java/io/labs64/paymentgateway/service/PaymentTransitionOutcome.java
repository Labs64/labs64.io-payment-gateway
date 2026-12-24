package io.labs64.paymentgateway.service;

import io.labs64.paymentgateway.entity.PaymentTransactionEntity;

/** Current locked transaction and whether the incoming update was accepted. */
public record PaymentTransitionOutcome(PaymentTransactionEntity transaction, boolean applied) {
}
