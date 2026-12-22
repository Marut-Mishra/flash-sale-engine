package dev.marut.flashsale;

import dev.marut.flashsale.gate.GateReconciler;
import dev.marut.flashsale.gate.StockGate;
import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.reservation.ExpiryService;
import dev.marut.flashsale.reservation.HoldResult;
import dev.marut.flashsale.reservation.HoldResult.Outcome;
import dev.marut.flashsale.reservation.Reservation;
import dev.marut.flashsale.reservation.ReservationRepository;
import dev.marut.flashsale.reservation.ReservationService;
import dev.marut.flashsale.strategy.StrategyType;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
        "flashsale.expiry.enabled=false",       // expiry driven manually
        "flashsale.gate-reconcile-interval-ms=3600000",  // reconcile driven manually
        "spring.datasource.hikari.maximum-pool-size=20"
})
class FlashSaleIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired ReservationService service;
    @Autowired ExpiryService expiry;
    @Autowired InventoryRepository inventory;
    @Autowired ReservationRepository reservations;
    @Autowired StockGate gate;
    @Autowired GateReconciler reconciler;
    @Autowired MeterRegistry metrics;

    @BeforeEach
    void clean() { reservations.deleteAll(); inventory.deleteAll(); }

    private String newSku(int stock) {
        String sku = "SKU-" + UUID.randomUUID().toString().substring(0, 8);
        inventory.save(Inventory.create(sku, "Limited sneaker", stock));
        gate.set(sku, stock);   // warm the Redis counter, as the create endpoint does
        return sku;
    }

    private int available(String sku) { return inventory.findById(sku).orElseThrow().getAvailable(); }

    /** Stock conservation: every unit is either on the shelf or inside a live reservation. */
    private void assertConserved(String sku, int total) {
        long live = reservations.sumQuantity(sku, List.of(Reservation.Status.HELD, Reservation.Status.CONFIRMED));
        assertThat(available(sku) + live).as("available + held + confirmed == total").isEqualTo(total);
        assertThat(available(sku)).isBetween(0, total);
    }

    // ---------- the core guarantee ----------

    /**
     * 400 buyers on 32 threads race for 100 units. No strategy may ever oversell. ATOMIC and PESSIMISTIC
     * must sell out exactly; OPTIMISTIC may leave stock unsold if buyers exhaust their retries
     * (reported as CONTENTION, never as a wrong sale), and the test prints how often that happened.
     */
    @ParameterizedTest
    @EnumSource(StrategyType.class)
    void neverOversellsUnderContention(StrategyType strategy) throws Exception {
        int stock = 100, buyers = 400, threads = 32;
        String sku = newSku(stock);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        Map<Outcome, AtomicInteger> outcomes = new EnumMap<>(Outcome.class);
        for (Outcome o : Outcome.values()) outcomes.put(o, new AtomicInteger());

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            String user = "user-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                HoldResult r = service.hold(sku, user, 1, null, strategy);
                outcomes.get(r.outcome()).incrementAndGet();
                return null;
            }));
        }
        long t0 = System.nanoTime();
        start.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        pool.shutdown();

        int held = outcomes.get(Outcome.HELD).get();
        System.out.printf("%-11s held=%d soldOut=%d contention=%d available=%d in %d ms%n",
                strategy, held, outcomes.get(Outcome.SOLD_OUT).get(),
                outcomes.get(Outcome.CONTENTION).get(), available(sku), ms);

        assertThat(held).isLessThanOrEqualTo(stock);                          // never oversold
        assertThat(gate.peek(sku)).as("Redis counter matches Postgres once quiet").isEqualTo(available(sku));
        assertThat(reservations.countBySkuAndStatus(sku, Reservation.Status.HELD)).isEqualTo(held);
        assertConserved(sku, stock);
        if (strategy != StrategyType.OPTIMISTIC) {
            assertThat(held).isEqualTo(stock);                                // sells out exactly
            assertThat(available(sku)).isZero();
        }
    }

    // ---------- business rules ----------

    @Test
    void sameUserCannotHoldTwice_andTheSecondAttemptReturnsTheStock() {
        String sku = newSku(10);
        assertThat(service.hold(sku, "alice", 1, null).outcome()).isEqualTo(Outcome.HELD);
        assertThat(service.hold(sku, "alice", 1, null).outcome()).isEqualTo(Outcome.ALREADY_RESERVED);
        assertThat(available(sku)).isEqualTo(9);                              // rollback returned the unit
        assertConserved(sku, 10);
    }

    @Test
    void retryWithSameIdempotencyKeyReturnsTheOriginalHold() {
        String sku = newSku(10);
        HoldResult first = service.hold(sku, "bob", 2, "checkout-123");
        HoldResult retry = service.hold(sku, "bob", 2, "checkout-123");

        assertThat(first.replayed()).isFalse();
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.reservation().getId()).isEqualTo(first.reservation().getId());
        assertThat(available(sku)).isEqualTo(8);                              // charged once
    }

    @Test
    void soldOutWhenNotEnoughStock() {
        String sku = newSku(1);
        assertThat(service.hold(sku, "a", 1, null).outcome()).isEqualTo(Outcome.HELD);
        assertThat(service.hold(sku, "b", 1, null).outcome()).isEqualTo(Outcome.SOLD_OUT);
    }

    @Test
    void confirmWithinHoldWindow() {
        String sku = newSku(5);
        UUID id = service.hold(sku, "carol", 1, null).reservation().getId();

        assertThat(service.confirm(id).getStatus()).isEqualTo(Reservation.Status.CONFIRMED);
        assertThatThrownBy(() -> service.confirm(id)).isInstanceOf(IllegalStateException.class);
        assertConserved(sku, 5);
    }

    @Test
    void cancelReturnsStockImmediately() {
        String sku = newSku(5);
        UUID id = service.hold(sku, "dave", 2, null).reservation().getId();
        assertThat(available(sku)).isEqualTo(3);

        service.cancel(id);

        assertThat(available(sku)).isEqualTo(5);
        assertThat(service.hold(sku, "dave", 1, null).outcome()).isEqualTo(Outcome.HELD);  // may try again
    }

    @Test
    void expiredHoldsReturnStockAndCannotBeConfirmed() {
        String sku = newSku(3);
        UUID id = service.hold(sku, "erin", 3, null).reservation().getId();
        assertThat(available(sku)).isZero();

        assertThat(expiry.expireBatch(Instant.now())).isZero();                         // not yet due
        assertThat(expiry.expireBatch(Instant.now().plus(Duration.ofHours(1)))).isEqualTo(1);

        assertThat(available(sku)).isEqualTo(3);
        assertThat(reservations.findById(id).orElseThrow().getStatus()).isEqualTo(Reservation.Status.EXPIRED);
        assertThatThrownBy(() -> service.confirm(id)).isInstanceOf(IllegalStateException.class);
        assertConserved(sku, 3);
    }

    /** Holds expiring while new buyers race for the freed units: conservation must still hold. */
    @Test
    void expiryRacingNewBuyersKeepsStockConsistent() throws Exception {
        int stock = 50;
        String sku = newSku(stock);
        for (int i = 0; i < stock; i++) service.hold(sku, "first-" + i, 1, null);
        assertThat(available(sku)).isZero();

        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<?>> futures = new ArrayList<>();
        futures.add(pool.submit(() -> expiry.expireBatch(Instant.now().plus(Duration.ofHours(1)))));
        for (int i = 0; i < 200; i++) {
            String user = "second-" + i;
            futures.add(pool.submit(() -> service.hold(sku, user, 1, null)));
        }
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertConserved(sku, stock);
    }

    // ---------- Redis stock gate ----------

    private double gateCount(String decision) {
        return metrics.counter("flashsale.gate", "decision", decision).count();
    }

    /** 10 units, 100 buyers: exactly 90 are turned away by Redis and never reach Postgres. */
    @Test
    void gateTurnsAwaySoldOutBuyersBeforePostgres() throws Exception {
        String sku = newSku(10);
        double rejectedBefore = gateCount("rejected");

        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<HoldResult>> futures = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            String user = "gate-" + i;
            futures.add(pool.submit(() -> service.hold(sku, user, 1, null)));
        }
        int held = 0;
        for (Future<HoldResult> f : futures) if (f.get(30, TimeUnit.SECONDS).outcome() == Outcome.HELD) held++;
        pool.shutdown();

        assertThat(held).isEqualTo(10);
        assertThat(gateCount("rejected") - rejectedBefore).isEqualTo(90.0);
        assertThat(gate.peek(sku)).isZero();
        assertConserved(sku, 10);
    }

    @Test
    void gateReleasesWhenPostgresRefuses_andOnCancel() {
        String sku = newSku(5);
        UUID id = service.hold(sku, "frank", 2, null).reservation().getId();
        assertThat(gate.peek(sku)).isEqualTo(3);

        // Duplicate user: Redis lets them through, Postgres refuses, the unit goes back to Redis.
        assertThat(service.hold(sku, "frank", 1, null).outcome()).isEqualTo(Outcome.ALREADY_RESERVED);
        assertThat(gate.peek(sku)).isEqualTo(3);

        service.cancel(id);
        assertThat(gate.peek(sku)).isEqualTo(5).isEqualTo(available(sku));
    }

    @Test
    void expiryReleasesToGate() {
        String sku = newSku(2);
        service.hold(sku, "gina", 2, null);
        assertThat(gate.peek(sku)).isZero();

        expiry.expireBatch(Instant.now().plus(Duration.ofHours(1)));

        assertThat(gate.peek(sku)).isEqualTo(2).isEqualTo(available(sku));
    }

    /** Cold key (Redis restarted, or never warmed): fail open and let Postgres decide. */
    @Test
    void missingCounterFailsOpenToPostgres() {
        String sku = "COLD-" + UUID.randomUUID().toString().substring(0, 8);
        inventory.save(Inventory.create(sku, "Cold start", 1));   // no gate.set

        assertThat(service.hold(sku, "hank", 1, null).outcome()).isEqualTo(Outcome.HELD);
        assertThat(service.hold(sku, "ivy", 1, null).outcome()).isEqualTo(Outcome.SOLD_OUT);
    }

    /** Counter too low (lost release): undersell until the reconciler copies the truth from Postgres. */
    @Test
    void reconcilerHealsDrift() {
        String sku = newSku(5);
        gate.set(sku, 0);                                            // simulate drift
        assertThat(service.hold(sku, "jack", 1, null).outcome()).isEqualTo(Outcome.SOLD_OUT);

        reconciler.reconcile();

        assertThat(gate.peek(sku)).isEqualTo(5);
        assertThat(service.hold(sku, "jack", 1, null).outcome()).isEqualTo(Outcome.HELD);
    }

    /** With the gate switched off per request, behaviour is the slice-1 path: Postgres alone. */
    @Test
    void gateCanBeBypassedPerRequest() {
        String sku = newSku(1);
        assertThat(service.hold(sku, "kim", 1, null, StrategyType.ATOMIC, false).outcome()).isEqualTo(Outcome.HELD);
        assertThat(gate.peek(sku)).isEqualTo(1);                     // untouched
        assertThat(service.hold(sku, "lee", 1, null, StrategyType.ATOMIC, false).outcome()).isEqualTo(Outcome.SOLD_OUT);
    }
}
