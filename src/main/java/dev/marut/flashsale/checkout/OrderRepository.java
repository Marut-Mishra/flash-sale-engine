package dev.marut.flashsale.checkout;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<PurchaseOrder, UUID> {

    Optional<PurchaseOrder> findByReservationId(UUID reservationId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM PurchaseOrder o WHERE o.id = :id")
    Optional<PurchaseOrder> lockById(@Param("id") UUID id);

    /** Orders that still need work and haven't been touched for a while. No lock: the provider is idempotent. */
    @Query(value = """
            SELECT id FROM orders
             WHERE status IN ('PAYMENT_PENDING', 'REFUND_REQUIRED') AND updated_at <= :before
             ORDER BY updated_at
             LIMIT :limit
            """, nativeQuery = true)
    List<UUID> findUnsettledIds(@Param("before") Instant before, @Param("limit") int limit);

    long countByStatus(PurchaseOrder.Status status);
}
