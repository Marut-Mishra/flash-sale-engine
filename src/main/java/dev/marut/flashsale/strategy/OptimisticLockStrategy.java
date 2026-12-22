package dev.marut.flashsale.strategy;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * Throws ObjectOptimisticLockingFailureException when another writer got there first; the
 * ReservationService retries the whole transaction a bounded number of times.
 */
@Component
public class OptimisticLockStrategy implements StockStrategy {

    private final InventoryRepository inventory;

    public OptimisticLockStrategy(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @Override public StrategyType type() { return StrategyType.OPTIMISTIC; }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Take take(String sku, int quantity) {
        Optional<Inventory> current = inventory.findById(sku);   // plain read, no lock
        if (current.isEmpty()) return Take.NOT_FOUND;
        Inventory inv = current.get();
        if (!inv.tryTake(quantity)) return Take.SOLD_OUT;
        // UPDATE ... WHERE version = :readVersion. Flush now so a conflict surfaces here, not at commit.
        inventory.saveAndFlush(inv);
        return Take.TAKEN;
    }
}
