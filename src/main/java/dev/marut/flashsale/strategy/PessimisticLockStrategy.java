package dev.marut.flashsale.strategy;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Component
public class PessimisticLockStrategy implements StockStrategy {

    private final InventoryRepository inventory;

    public PessimisticLockStrategy(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @Override public StrategyType type() { return StrategyType.PESSIMISTIC; }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Take take(String sku, int quantity) {
        Optional<Inventory> locked = inventory.lockBySku(sku);   // blocks until the row is ours
        if (locked.isEmpty()) return Take.NOT_FOUND;
        // Dirty checking writes the new value (and bumps @Version) at commit, still under the lock.
        return locked.get().tryTake(quantity) ? Take.TAKEN : Take.SOLD_OUT;
    }
}
