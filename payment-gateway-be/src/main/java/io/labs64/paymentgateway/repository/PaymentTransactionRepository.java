package io.labs64.paymentgateway.repository;

import java.util.Optional;
import java.util.UUID;

import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Repository for {@link PaymentTransactionEntity}.
 * All queries are scoped by tenantId for multi-tenancy.
 */
public interface PaymentTransactionRepository extends JpaRepository<PaymentTransactionEntity, UUID> {

    Optional<PaymentTransactionEntity> findByIdAndTenantId(UUID id, String tenantId);

    @Query("""
            SELECT CASE WHEN COUNT(t) > 0 THEN true ELSE false END
            FROM PaymentTransactionEntity t
            WHERE t.tenantId = :tenantId AND t.payment.paymentProviderId = :providerId
            """)
    boolean existsByTenantAndProvider(@Param("tenantId") String tenantId, @Param("providerId") UUID providerId);

    Optional<PaymentTransactionEntity> findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(
            String tenantId, UUID paymentId, PaymentTransactionStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT pt
            FROM PaymentTransactionEntity pt
            WHERE pt.id = :id
              AND pt.tenantId = :tenantId
            """)
    Optional<PaymentTransactionEntity> findByIdAndTenantIdForUpdate(
            @Param("id") UUID id,
            @Param("tenantId") String tenantId);

    @Query("""
            SELECT pt
            FROM PaymentTransactionEntity pt
            WHERE pt.tenantId = :tenantId
              AND (:paymentId IS NULL OR pt.paymentId = :paymentId)
              AND (:status IS NULL OR pt.status = :status)
            """)
    Page<PaymentTransactionEntity> searchByTenantId(
            @Param("tenantId") String tenantId,
            @Param("paymentId") UUID paymentId,
            @Param("status") PaymentTransactionStatus status,
            Pageable pageable);

}
