package dev.marut.flashsale.reservation;

import dev.marut.flashsale.gate.StockGate;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.strategy.StockStrategy;
import dev.marut.flashsale.strategy.StrategyType;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class ReservationService {

    private final Map<StrategyType, StockStrategy> strategies = new EnumMap<>(StrategyType.class);
    private final ReservationRepository reservations;
    private final InventoryRepository inventory;
    private final TransactionTemplate tx;
    private final ReservationProperties props;
    private final MeterRegistry metrics;
    private final StockGate gate;

    public ReservationService(List<StockStrategy> strategyBeans, ReservationRepository reservations,
                              InventoryRepository inventory, TransactionTemplate tx,
                              ReservationProperties props, MeterRegistry metrics, StockGate gate) {
        this.gate = gate;
        strategyBeans.forEach(s -> strategies.put(s.type(), s));
        this.reservations = reservations;
        this.inventory = inventory;
        this.tx = tx;
        this.props = props;
        this.metrics = metrics;
    }

    public HoldResult hold(String sku, String userId, int quantity, String idempotencyKey) {
        return hold(sku, userId, quantity, idempotencyKey, props.strategy());
    }

    /**
     * Take stock and create a HELD reservation in ONE transaction: either both happen or neither.
     * The OPTIMISTIC strategy retries the whole transaction on a version conflict, with jitter.
     */
    public HoldResult hold(String sku, String userId, int quantity, String idempotencyKey, StrategyType type) {
        return hold(sku, userId, quantity, idempotencyKey, type, props.redisGate());
    }

    /**
     * With the gate on, Redis answers most sold-out buyers without touching Postgres. If Redis let a
     * buyer through but Postgres did not take the stock (sold out, duplicate, replay, contention, error),
     * the unit goes back to the Redis counter so later buyers aren't turned away wrongly.
     */
    public HoldResult hold(String sku, String userId, int quantity, String idempotencyKey,
                           StrategyType type, boolean useGate) {
        StockGate.Decision decision = useGate ? gate.tryTake(sku, quantity) : StockGate.Decision.UNGATED;
        if (decision == StockGate.Decision.REJECTED) {
            metrics.counter("flashsale.holds", "strategy", type.name(), "outcome", "sold_out_gated").increment();
            return HoldResult.soldOut();
        }
        HoldResult result = null;
        try {
            result = holdInDatabase(sku, userId, quantity, idempotencyKey, type);
            return result;
        } finally {
            boolean dbTookStock = result != null && result.outcome() == HoldResult.Outcome.HELD && !result.replayed();
            if (decision == StockGate.Decision.RESERVED && !dbTookStock) gate.release(sku, quantity);
        }
    }

    private HoldResult holdInDatabase(String sku, String userId, int quantity, String idempotencyKey, StrategyType type) {
        StockStrategy strategy = strategies.get(type);
        int maxAttempts = type == StrategyType.OPTIMISTIC ? props.optimisticMaxAttempts() : 1;
        Timer.Sample sample = Timer.start(metrics);
        HoldResult result = null;
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    result = tx.execute(status -> holdOnce(strategy, sku, userId, quantity, idempotencyKey));
                    return result;
                } catch (ObjectOptimisticLockingFailureException e) {
                    metrics.counter("flashsale.optimistic.conflicts").increment();
                    if (attempt >= maxAttempts) {
                        result = HoldResult.contention();
                        return result;
                    }
                    sleepJitter(attempt);
                } catch (DataIntegrityViolationException e) {
                    // A unique index fired and the transaction rolled back (stock returned with it):
                    // either a concurrent retry with the same idempotency key won, or this user
                    // already holds a live reservation for this SKU.
                    if (idempotencyKey != null) {
                        Optional<Reservation> winner = reservations.findByIdempotencyKey(idempotencyKey);
                        if (winner.isPresent()) {
                            result = HoldResult.replayed(winner.get());
                            return result;
                        }
                    }
                    result = HoldResult.alreadyReserved();
                    return result;
                }
            }
        } finally {
            String outcome = result == null ? "error" : result.outcome().name().toLowerCase();
            sample.stop(metrics.timer("flashsale.hold.duration", "strategy", type.name(), "outcome", outcome));
            metrics.counter("flashsale.holds", "strategy", type.name(), "outcome", outcome).increment();
        }
    }

    private HoldResult holdOnce(StockStrategy strategy, String sku, String userId, int quantity, String idempotencyKey) {
        if (idempotencyKey != null) {
            Optional<Reservation> existing = reservations.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) return HoldResult.replayed(existing.get());
        }
        switch (strategy.take(sku, quantity)) {
            case NOT_FOUND -> throw new NotFoundException("Unknown SKU: " + sku);
            case SOLD_OUT -> { return HoldResult.soldOut(); }
            case TAKEN -> { }
        }
        Reservation r = Reservation.held(sku, userId, quantity, idempotencyKey,
                Instant.now().plus(props.holdDuration()));
        reservations.saveAndFlush(r);   // unique-index violations surface here, inside the transaction
        return HoldResult.held(r);
    }

    /** Payment succeeded: HELD → CONFIRMED, only while the hold is still valid. */
    public Reservation confirm(UUID id) {
        return tx.execute(status -> {
            if (reservations.confirmIfHeld(id) == 1) {
                metrics.counter("flashsale.confirmed").increment();
                return reservations.findById(id).orElseThrow();
            }
            Reservation r = reservations.findById(id)
                    .orElseThrow(() -> new NotFoundException("Unknown reservation: " + id));
            throw new IllegalStateException(r.getStatus() == Reservation.Status.HELD
                    ? "Hold expired at " + r.getExpiresAt()
                    : "Reservation is " + r.getStatus() + ", not HELD");
        });
    }

    /** Buyer abandoned checkout: HELD → CANCELLED and the units go back on sale immediately. */
    public Reservation cancel(UUID id) {
        return tx.execute(status -> {
            Reservation r = reservations.lockById(id)
                    .orElseThrow(() -> new NotFoundException("Unknown reservation: " + id));
            r.cancel(Instant.now());
            inventory.restore(r.getSku(), r.getQuantity());
            gate.releaseAfterCommit(r.getSku(), r.getQuantity());
            metrics.counter("flashsale.cancelled").increment();
            return r;
        });
    }

    /**
     * Saga compensation: release a hold if it is still HELD. Joins the caller's transaction, so the
     * cancellation commits together with the order's FAILED status. Returns false if the hold had
     * already ended (expired or cancelled), so there is nothing to compensate.
     */
    public boolean cancelIfHeld(UUID id) {
        Boolean cancelled = tx.execute(status -> {
            Reservation r = reservations.lockById(id)
                    .orElseThrow(() -> new NotFoundException("Unknown reservation: " + id));
            if (r.getStatus() != Reservation.Status.HELD) return false;
            r.cancel(Instant.now());
            inventory.restore(r.getSku(), r.getQuantity());
            gate.releaseAfterCommit(r.getSku(), r.getQuantity());
            metrics.counter("flashsale.cancelled").increment();
            return true;
        });
        return Boolean.TRUE.equals(cancelled);
    }

    public Reservation get(UUID id) {
        return reservations.findById(id).orElseThrow(() -> new NotFoundException("Unknown reservation: " + id));
    }

    private static void sleepJitter(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(1, 2L + 3L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
