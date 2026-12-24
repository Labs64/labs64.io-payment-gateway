package io.labs64.paymentgateway.repository;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Repository for tenant-owned payment provider state and PSP configuration.
 */
public interface PaymentProviderRepository extends JpaRepository<PaymentProviderEntity, UUID> {

    Optional<PaymentProviderEntity> findByTenantIdAndId(String tenantId, UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentProviderEntity p WHERE p.tenantId = :tenantId AND p.id = :id")
    Optional<PaymentProviderEntity> findByTenantIdAndIdForUpdate(@Param("tenantId") String tenantId, @Param("id") UUID id);

    @Query("""
            SELECT pm
            FROM PaymentProviderEntity pm
            WHERE pm.tenantId = :tenantId
              AND pm.provider IN :providers
              AND (:active IS NULL OR pm.active = :active)
            """)
    Page<PaymentProviderEntity> searchByTenantIdAndProviders(
            @Param("tenantId") String tenantId,
            @Param("providers") Set<String> providers,
            @Param("active") Boolean active,
            Pageable pageable);

    int deleteByTenantIdAndId(String tenantId, UUID id);
}
