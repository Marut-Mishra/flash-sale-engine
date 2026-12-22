package dev.marut.flashsale.gate;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically copies Postgres's `available` into the Redis counters, so any drift (a lost release,
 * a Redis restart, a race between a release and a reconcile) heals within one interval.
 * A brief window where Redis reads high is harmless (Postgres rejects); low only delays a sale.
 */
@Component
@ConditionalOnProperty(name = "flashsale.redis-gate", havingValue = "true", matchIfMissing = true)
public class GateReconciler {

    private static final Logger log = LoggerFactory.getLogger(GateReconciler.class);

    private final InventoryRepository inventory;
    private final StockGate gate;

    public GateReconciler(InventoryRepository inventory, StockGate gate) {
        this.inventory = inventory;
        this.gate = gate;
    }

    @Scheduled(fixedDelayString = "${flashsale.gate-reconcile-interval-ms:5000}",
               initialDelayString = "${flashsale.gate-reconcile-interval-ms:5000}")
    public void tick() {
        try {
            reconcile();
        } catch (Exception e) {
            log.warn("Gate reconcile failed: {}", e.getMessage());
        }
    }

    /** Public for tests. Fine for a demo catalogue; at scale, reconcile only SKUs on sale. */
    public int reconcile() {
        int n = 0;
        for (Inventory i : inventory.findAll()) {
            gate.set(i.getSku(), i.getAvailable());
            n++;
        }
        return n;
    }
}
