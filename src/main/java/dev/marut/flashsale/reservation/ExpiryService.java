package dev.marut.flashsale.reservation;

import dev.marut.flashsale.gate.StockGate;
import dev.marut.flashsale.inventory.InventoryRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/** Returns abandoned holds to stock. SKIP LOCKED makes it safe to run on every node. */
@Component
public class ExpiryService {

    static final int BATCH = 200;

    private final ReservationRepository reservations;
    private final InventoryRepository inventory;
    private final MeterRegistry metrics;
    private final StockGate gate;

    public ExpiryService(ReservationRepository reservations, InventoryRepository inventory, MeterRegistry metrics,
                         StockGate gate) {
        this.gate = gate;
        this.reservations = reservations;
        this.inventory = inventory;
        this.metrics = metrics;
    }

    /** Public for tests: pass a future `now` to expire holds without waiting. */
    @Transactional
    public int expireBatch(Instant now) {
        List<Reservation> expired = reservations.lockExpired(now, BATCH);
        for (Reservation r : expired) {
            r.expire(now);
            inventory.restore(r.getSku(), r.getQuantity());
            gate.releaseAfterCommit(r.getSku(), r.getQuantity());
        }
        if (!expired.isEmpty()) metrics.counter("flashsale.expired").increment(expired.size());
        return expired.size();
    }
}
