package dev.marut.flashsale.reservation;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReservationRepository extends JpaRepository<Reservation, UUID> {

    Optional<Reservation> findByIdempotencyKey(String idempotencyKey);

    long countBySkuAndStatus(String sku, Reservation.Status status);

    @Query("SELECT COALESCE(SUM(r.quantity), 0) FROM Reservation r WHERE r.sku = :sku AND r.status IN :statuses")
    long sumQuantity(@Param("sku") String sku, @Param("statuses") Collection<Reservation.Status> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.id = :id")
    Optional<Reservation> lockById(@Param("id") UUID id);

    /**
     * Confirm only if still HELD and not past its deadline, judged by the database clock.
     * If the sweeper is expiring this row at the same moment, this UPDATE waits for its row lock,
     * then re-checks the WHERE against the committed row and matches nothing: no lost race.
     */
    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE reservations SET status = 'CONFIRMED', confirmed_at = now()
             WHERE id = :id AND status = 'HELD' AND expires_at > now()
            """, nativeQuery = true)
    int confirmIfHeld(@Param("id") UUID id);

    /** Holds past their deadline, locked for this sweeper; other sweeper nodes skip them. */
    @Query(value = """
            SELECT * FROM reservations
             WHERE status = 'HELD' AND expires_at <= :now
             ORDER BY expires_at
             LIMIT :limit
             FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Reservation> lockExpired(@Param("now") Instant now, @Param("limit") int limit);
}
