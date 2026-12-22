package dev.marut.flashsale.inventory;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface InventoryRepository extends JpaRepository<Inventory, String> {

    /**
     * ATOMIC strategy: check and decrement in one statement. Postgres row-locks during the UPDATE and
     * re-evaluates the WHERE after any concurrent writer commits, so two buyers can never both take
     * the last unit. Bumps `version` so optimistic readers notice the change.
     */
    @Modifying
    @Query(value = """
            UPDATE inventory
               SET available = available - :qty, version = version + 1, updated_at = now()
             WHERE sku = :sku AND available >= :qty
            """, nativeQuery = true)
    int decrementIfAvailable(@Param("sku") String sku, @Param("qty") int qty);

    /** Return stock from a cancelled or expired hold. Also bumps `version`. */
    @Modifying
    @Query(value = """
            UPDATE inventory
               SET available = available + :qty, version = version + 1, updated_at = now()
             WHERE sku = :sku
            """, nativeQuery = true)
    int restore(@Param("sku") String sku, @Param("qty") int qty);

    /** PESSIMISTIC strategy: SELECT ... FOR UPDATE — buyers of one SKU queue on this row lock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM Inventory i WHERE i.sku = :sku")
    Optional<Inventory> lockBySku(@Param("sku") String sku);
}
