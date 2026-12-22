package dev.marut.flashsale.strategy;

import dev.marut.flashsale.inventory.InventoryRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class AtomicUpdateStrategy implements StockStrategy {

    private final InventoryRepository inventory;

    public AtomicUpdateStrategy(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @Override public StrategyType type() { return StrategyType.ATOMIC; }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Take take(String sku, int quantity) {
        if (inventory.decrementIfAvailable(sku, quantity) == 1) return Take.TAKEN;
        // 0 rows: either the SKU doesn't exist or there isn't enough stock. Only now pay for a read.
        return inventory.existsById(sku) ? Take.SOLD_OUT : Take.NOT_FOUND;
    }
}
