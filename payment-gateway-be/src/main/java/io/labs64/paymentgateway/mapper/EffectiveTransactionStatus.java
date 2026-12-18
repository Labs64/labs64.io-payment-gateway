package io.labs64.paymentgateway.mapper;

import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.model.StatusDetails;
import org.hibernate.Hibernate;

/** Displays an abandoned provider call consistently across payment projections. */
final class EffectiveTransactionStatus {
    private EffectiveTransactionStatus() { }

    static StatusDetails details(final PaymentTransactionEntity transaction) {
        if (transaction == null) {
            return null;
        }

        boolean abandoned = transaction.isAbandonedProviderCall();
        final PaymentEntity payment = transaction.getPayment();

        if (payment != null && Hibernate.isInitialized(payment)
                && (payment.getLeaseToken() == null || payment.getLeaseExpiresAt() == null)) {
            abandoned = transaction.isProviderCallInProgress();
        }

        if (abandoned && transaction.getStatus() == PaymentTransactionStatus.PENDING) {
            return new StatusDetails().code("RECONCILIATION_REQUIRED")
                    .message("The payment result is unknown and requires reconciliation before retrying.");
        }

        return transaction.getStatusDetails();
    }
}
