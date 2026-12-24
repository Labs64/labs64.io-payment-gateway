package io.labs64.paymentgateway.repository;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persists incident delivery in the same transaction as the payment outcome. */
@Repository
public class DuplicatePaymentSuccessOutboxRepository {
    private final JdbcTemplate jdbc;
    private final long leaseMillis;
    private final int maxRetries;

    public DuplicatePaymentSuccessOutboxRepository(final JdbcTemplate jdbc,
            @Value("${payment-gateway.incident-delivery-lease:PT5M}") final Duration leaseDuration,
            @Value("${payment-gateway.incident-delivery-max-retries:-1}") final int maxRetries) {
        this.jdbc = jdbc;
        this.leaseMillis = leaseDuration.toMillis();
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("Incident delivery lease must be at least one millisecond.");
        }
        if (maxRetries < -1) {
            throw new IllegalArgumentException("Incident delivery max retries must be -1 or non-negative.");
        }
        this.maxRetries = maxRetries;
    }

    public record Incident(UUID id, UUID token, String tenantId, UUID paymentId,
            UUID firstTransactionId, UUID duplicateTransactionId, String correlationId,
            OffsetDateTime createdAt, int attemptCount) { }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordDuplicateSuccess(final String tenantId, final UUID paymentId, final UUID transactionId,
            final String correlationId) {
        jdbc.update("""
                INSERT INTO duplicate_payment_success_outbox
                    (id, tenant_id, payment_id, first_transaction_id, duplicate_transaction_id, correlation_id)
                SELECT ?, ?, ?, t.id, ?, ? FROM payment_transaction t
                WHERE t.tenant_id = ? AND t.payment_id = ? AND t.status = 'SUCCESS' AND t.id <> ?
                ORDER BY t.created_at, t.id LIMIT 1
                ON CONFLICT (duplicate_transaction_id) DO NOTHING
                """, UUID.randomUUID(), tenantId, paymentId, transactionId, correlationId, tenantId, paymentId, transactionId);
    }

    @Transactional
    public Incident claim() {
        final UUID token = UUID.randomUUID();
        final List<Incident> incidents = jdbc.query("""
                UPDATE duplicate_payment_success_outbox SET lease_token = ?,
                    lease_expires_at = clock_timestamp() + (? * interval '1 millisecond')
                WHERE id = (SELECT id FROM duplicate_payment_success_outbox
                    WHERE next_attempt_at <= clock_timestamp()
                    AND (lease_expires_at IS NULL OR lease_expires_at <= clock_timestamp())
                    AND (? = -1 OR failed_attempt_count <= ?)
                    ORDER BY next_attempt_at, created_at FOR UPDATE SKIP LOCKED LIMIT 1)
                RETURNING id, tenant_id, payment_id, first_transaction_id, duplicate_transaction_id, correlation_id, created_at,
                    failed_attempt_count + 1 AS attempt_count
                """, (rs, row) -> new Incident(rs.getObject("id", UUID.class), token,
                    rs.getString("tenant_id"), rs.getObject("payment_id", UUID.class),
                    rs.getObject("first_transaction_id", UUID.class),
                    rs.getObject("duplicate_transaction_id", UUID.class),
                    rs.getString("correlation_id"), rs.getObject("created_at", OffsetDateTime.class),
                    rs.getInt("attempt_count")),
                    token, leaseMillis, maxRetries, maxRetries);
        return incidents.isEmpty() ? null : incidents.get(0);
    }

    @Transactional
    public boolean retry(final Incident incident, final Duration delay) {
        return jdbc.update("""
                UPDATE duplicate_payment_success_outbox SET lease_token = NULL, lease_expires_at = NULL,
                    failed_attempt_count = failed_attempt_count + 1,
                    next_attempt_at = clock_timestamp() + (? * interval '1 millisecond')
                WHERE id = ? AND lease_token = ?
                """, delay.toMillis(), incident.id(), incident.token()) == 1;
    }

    /** Called after the failed delivery attempt has been recorded. */
    public boolean retryLimitReached(final int deliveryAttemptNumber) {
        return maxRetries >= 0 && deliveryAttemptNumber > maxRetries;
    }

    @Transactional
    public void complete(final Incident incident) {
        jdbc.update("DELETE FROM duplicate_payment_success_outbox WHERE id = ? AND lease_token = ?",
                incident.id(), incident.token());
    }
}
