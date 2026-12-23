package dev.marut.flashsale;

import dev.marut.flashsale.checkout.CheckoutService;
import dev.marut.flashsale.checkout.OrderRepository;
import dev.marut.flashsale.checkout.PurchaseOrder;
import dev.marut.flashsale.gate.StockGate;
import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.outbox.OutboxEvent;
import dev.marut.flashsale.outbox.OutboxRelay;
import dev.marut.flashsale.outbox.OutboxRepository;
import dev.marut.flashsale.payment.FakePaymentGateway;
import dev.marut.flashsale.payment.FakePaymentGateway.Scripted;
import dev.marut.flashsale.reservation.ExpiryService;
import dev.marut.flashsale.reservation.Reservation;
import dev.marut.flashsale.reservation.ReservationRepository;
import dev.marut.flashsale.reservation.ReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
        "flashsale.expiry.enabled=false",
        "flashsale.gate-reconcile-interval-ms=3600000",
        "flashsale.payment.latency-ms=0",
        "flashsale.payment.recovery-enabled=false",     // recovery driven manually
        "flashsale.outbox.enabled=false"                // relay driven manually
})
class CheckoutSagaTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired CheckoutService checkout;
    @Autowired ReservationService reservationService;
    @Autowired ExpiryService expiry;
    @Autowired OutboxRelay relay;
    @Autowired FakePaymentGateway gateway;
    @Autowired StockGate gate;
    @Autowired InventoryRepository inventory;
    @Autowired ReservationRepository reservations;
    @Autowired OrderRepository orders;
    @Autowired OutboxRepository outbox;

    @BeforeEach
    void clean() { outbox.deleteAll(); orders.deleteAll(); reservations.deleteAll(); inventory.deleteAll(); }

    // ---------- helpers ----------

    private String newSku(int stock) {
        String sku = "SKU-" + UUID.randomUUID().toString().substring(0, 8);
        inventory.save(Inventory.create(sku, "Limited sneaker", stock, 500_000));   // ₹5,000
        gate.set(sku, stock);
        return sku;
    }

    private UUID hold(String sku, String user) {
        return reservationService.hold(sku, user, 1, null).reservation().getId();
    }

    private int available(String sku) { return inventory.findById(sku).orElseThrow().getAvailable(); }

    private Reservation.Status reservationStatus(UUID id) { return reservations.findById(id).orElseThrow().getStatus(); }

    private Set<String> eventTypes(UUID orderId) {
        return outbox.findByAggregateIdOrderByCreatedAt(orderId).stream().map(OutboxEvent::getType).collect(Collectors.toSet());
    }

    private static Instant later() { return Instant.now().plus(Duration.ofHours(1)); }

    // ---------- saga paths ----------

    @Test
    void happyPath_paysConfirmsAndEmitsEvents() {
        String sku = newSku(5);
        UUID rid = hold(sku, "alice");

        PurchaseOrder o = checkout.checkout(rid);

        assertThat(o.getStatus()).isEqualTo(PurchaseOrder.Status.PAID);
        assertThat(o.getAmountPaise()).isEqualTo(500_000);
        assertThat(reservationStatus(rid)).isEqualTo(Reservation.Status.CONFIRMED);
        assertThat(available(sku)).isEqualTo(4);
        assertThat(eventTypes(o.getId())).containsExactlyInAnyOrder("OrderCreated", "OrderPaid");
    }

    @Test
    void declinedPayment_compensatesByReleasingTheHold() {
        String sku = newSku(5);
        UUID rid = hold(sku, "bob");
        gateway.script(Scripted.DECLINE);

        PurchaseOrder o = checkout.checkout(rid);

        assertThat(o.getStatus()).isEqualTo(PurchaseOrder.Status.FAILED);
        assertThat(reservationStatus(rid)).isEqualTo(Reservation.Status.CANCELLED);
        assertThat(available(sku)).isEqualTo(5);                    // stock back on sale
        assertThat(gate.peek(sku)).isEqualTo(5);                    // and in the Redis gate
        assertThat(eventTypes(o.getId())).containsExactlyInAnyOrder("OrderCreated", "OrderFailed");
    }

    @Test
    void lostPaymentResponse_staysPending_thenRecoverySettlesIt() {
        String sku = newSku(5);
        UUID rid = hold(sku, "carol");
        gateway.script(Scripted.TIMEOUT_THEN_SUCCEED);
        int chargesBefore = gateway.totalCharges();

        PurchaseOrder o = checkout.checkout(rid);
        assertThat(o.getStatus()).isEqualTo(PurchaseOrder.Status.PAYMENT_PENDING);
        assertThat(reservationStatus(rid)).isEqualTo(Reservation.Status.HELD);

        checkout.recoverBatch(later());

        assertThat(checkout.get(o.getId()).getStatus()).isEqualTo(PurchaseOrder.Status.PAID);
        assertThat(reservationStatus(rid)).isEqualTo(Reservation.Status.CONFIRMED);
        assertThat(gateway.totalCharges() - chargesBefore).as("re-asking never re-charges").isEqualTo(1);
    }

    @Test
    void lostDecline_isCompensatedByRecovery() {
        String sku = newSku(5);
        UUID rid = hold(sku, "dan");
        gateway.script(Scripted.TIMEOUT_THEN_DECLINE);

        PurchaseOrder o = checkout.checkout(rid);
        checkout.recoverBatch(later());

        assertThat(checkout.get(o.getId()).getStatus()).isEqualTo(PurchaseOrder.Status.FAILED);
        assertThat(available(sku)).isEqualTo(5);
    }

    /** The nastiest race: the customer was charged, but their hold expired while the payment was in flight. */
    @Test
    void paidAfterHoldExpired_isRefunded_andStockStaysOnSale() {
        String sku = newSku(1);
        UUID rid = hold(sku, "erin");
        gateway.script(Scripted.TIMEOUT_THEN_SUCCEED);

        PurchaseOrder o = checkout.checkout(rid);                     // response lost → PENDING
        expiry.expireBatch(later());                                  // hold expires, unit goes back on sale
        assertThat(available(sku)).isEqualTo(1);

        checkout.recoverBatch(later());                               // provider says SUCCEEDED, too late

        PurchaseOrder after = checkout.get(o.getId());
        assertThat(after.getStatus()).isEqualTo(PurchaseOrder.Status.REFUNDED);
        assertThat(gateway.isRefunded(after.getPaymentRef())).isTrue();
        assertThat(reservationStatus(rid)).isEqualTo(Reservation.Status.EXPIRED);
        assertThat(available(sku)).isEqualTo(1);                      // not sold twice
        assertThat(eventTypes(o.getId())).contains("OrderRefundRequired", "OrderRefunded");
    }

    // ---------- idempotency and concurrency ----------

    @Test
    void checkoutIsIdempotent() {
        String sku = newSku(5);
        UUID rid = hold(sku, "frank");
        int chargesBefore = gateway.totalCharges();

        PurchaseOrder first = checkout.checkout(rid);
        PurchaseOrder again = checkout.checkout(rid);

        assertThat(again.getId()).isEqualTo(first.getId());
        assertThat(gateway.totalCharges() - chargesBefore).isEqualTo(1);
    }

    /** A double-clicked "Pay" button, ten times over: one order, one charge. */
    @Test
    void concurrentCheckoutsOfOneHold_chargeOnce() throws Exception {
        String sku = newSku(5);
        UUID rid = hold(sku, "gina");
        int chargesBefore = gateway.totalCharges();

        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PurchaseOrder>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> { start.await(); return checkout.checkout(rid); }));
        }
        start.countDown();
        Set<UUID> orderIds = ConcurrentHashMap.newKeySet();
        for (Future<PurchaseOrder> f : futures) orderIds.add(f.get(30, TimeUnit.SECONDS).getId());
        pool.shutdown();

        assertThat(orderIds).hasSize(1);
        assertThat(orders.count()).isEqualTo(1);
        assertThat(gateway.totalCharges() - chargesBefore).isEqualTo(1);
        assertThat(checkout.get(orderIds.iterator().next()).getStatus()).isEqualTo(PurchaseOrder.Status.PAID);
    }

    @Test
    void cannotCheckOutAnEndedHold() {
        String sku = newSku(5);
        UUID rid = hold(sku, "hank");
        reservationService.cancel(rid);

        assertThatThrownBy(() -> checkout.checkout(rid)).isInstanceOf(IllegalStateException.class);
        assertThat(orders.count()).isZero();
    }

    // ---------- outbox ----------

    @Test
    void outboxRelayPublishesEveryEventOnce() {
        String sku = newSku(5);
        checkout.checkout(hold(sku, "ivy"));
        checkout.checkout(hold(sku, "jack"));
        assertThat(outbox.countByPublishedAtIsNull()).isEqualTo(4);   // 2 × (OrderCreated + OrderPaid)

        assertThat(relay.publishBatch()).isEqualTo(4);
        assertThat(relay.publishBatch()).isZero();                    // nothing published twice
        assertThat(outbox.countByPublishedAtIsNull()).isZero();
    }
}
