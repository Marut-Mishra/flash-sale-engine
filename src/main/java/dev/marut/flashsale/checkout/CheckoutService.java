package dev.marut.flashsale.checkout;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.outbox.OutboxWriter;
import dev.marut.flashsale.payment.PaymentGateway;
import dev.marut.flashsale.payment.PaymentProperties;
import dev.marut.flashsale.reservation.NotFoundException;
import dev.marut.flashsale.reservation.Reservation;
import dev.marut.flashsale.reservation.ReservationRepository;
import dev.marut.flashsale.reservation.ReservationService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Checkout as a saga of three local steps. The payment call sits BETWEEN transactions, never inside one:
 * holding a DB transaction (and its row locks and pooled connection) open while waiting on a third party
 * is how a slow provider takes the whole database down with it.
 *
 *   1. tx:  lock reservation → create order PAYMENT_PENDING (one per reservation) → outbox OrderCreated
 *   2. --   charge the provider with the order's paymentRef (idempotent)
 *   3. tx:  settle: confirm the hold → PAID, or compensate → FAILED / REFUND_REQUIRED
 *
 * If the process dies between steps, or the provider times out, the order stays PAYMENT_PENDING and
 * {@link #recoverBatch} re-asks the provider with the same paymentRef. That re-ask is safe because the
 * provider is idempotent, so recovery can run on every node without double-charging anyone.
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final OrderRepository orders;
    private final ReservationRepository reservations;
    private final ReservationService reservationService;
    private final InventoryRepository inventory;
    private final PaymentGateway gateway;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final PaymentProperties props;
    private final MeterRegistry metrics;

    public CheckoutService(OrderRepository orders, ReservationRepository reservations,
                           ReservationService reservationService, InventoryRepository inventory,
                           PaymentGateway gateway, OutboxWriter outbox, TransactionTemplate tx,
                           PaymentProperties props, MeterRegistry metrics) {
        this.orders = orders;
        this.reservations = reservations;
        this.reservationService = reservationService;
        this.inventory = inventory;
        this.gateway = gateway;
        this.outbox = outbox;
        this.tx = tx;
        this.props = props;
        this.metrics = metrics;
    }

    /** Idempotent: checking out the same reservation again returns the same order and never charges twice. */
    public PurchaseOrder checkout(UUID reservationId) {
        PurchaseOrder order = tx.execute(status -> openOrder(reservationId));                    // step 1
        if (order.getStatus() != PurchaseOrder.Status.PAYMENT_PENDING) return order;              // already settled
        PaymentGateway.Status result = chargeSafely(order);                                       // step 2
        PurchaseOrder settled = settle(order.getId(), result);                                    // step 3
        return refundIfRequired(settled);
    }

    private PurchaseOrder openOrder(UUID reservationId) {
        Reservation r = reservations.lockById(reservationId)      // serialises concurrent checkouts of one hold
                .orElseThrow(() -> new NotFoundException("Unknown reservation: " + reservationId));
        Optional<PurchaseOrder> existing = orders.findByReservationId(reservationId);
        if (existing.isPresent()) return existing.get();
        if (r.getStatus() != Reservation.Status.HELD) {
            throw new IllegalStateException("Reservation is " + r.getStatus() + ", not HELD");
        }
        if (!r.getExpiresAt().isAfter(Instant.now())) {
            throw new IllegalStateException("Hold expired at " + r.getExpiresAt());
        }
        Inventory item = inventory.findById(r.getSku()).orElseThrow();
        PurchaseOrder o = PurchaseOrder.pending(reservationId, item.getPricePaise() * r.getQuantity());
        orders.saveAndFlush(o);
        outbox.append(o.getId(), "OrderCreated", Map.of(
                "orderId", o.getId(), "reservationId", reservationId, "sku", r.getSku(),
                "userId", r.getUserId(), "amountPaise", o.getAmountPaise()));
        return o;
    }

    private PaymentGateway.Status chargeSafely(PurchaseOrder o) {
        try {
            return gateway.charge(o.getPaymentRef(), o.getAmountPaise());
        } catch (RuntimeException e) {
            log.warn("Payment call failed for order {}: {}", o.getId(), e.getMessage());
            return PaymentGateway.Status.UNKNOWN;     // we don't know whether money moved: never assume
        }
    }

    /** Step 3. Guarded: only a PAYMENT_PENDING order is settled, so duplicate or late results are no-ops. */
    PurchaseOrder settle(UUID orderId, PaymentGateway.Status result) {
        return tx.execute(status -> {
            PurchaseOrder o = orders.lockById(orderId).orElseThrow();
            if (o.getStatus() != PurchaseOrder.Status.PAYMENT_PENDING) return o;
            UUID reservationId = o.getReservationId();

            switch (result) {
                case SUCCEEDED -> {
                    // confirmIfHeld clears the persistence context, so re-read the (still locked) order after it.
                    boolean confirmed = reservations.confirmIfHeld(reservationId) == 1;
                    o = orders.findById(orderId).orElseThrow();
                    if (confirmed) {
                        o.markPaid();
                        outbox.append(orderId, "OrderPaid", Map.of("orderId", orderId, "amountPaise", o.getAmountPaise()));
                        count("paid");
                    } else {
                        // Money taken, but the hold expired (or was cancelled) while payment was in flight.
                        o.markRefundRequired("Hold ended before payment settled");
                        outbox.append(orderId, "OrderRefundRequired", Map.of("orderId", orderId));
                        count("refund_required");
                    }
                }
                case DECLINED -> {
                    o.markFailed("Payment declined");
                    reservationService.cancelIfHeld(reservationId);      // compensation: stock back on sale
                    outbox.append(orderId, "OrderFailed", Map.of("orderId", orderId, "reason", "declined"));
                    count("failed");
                }
                case UNKNOWN -> {
                    o.recordUnknown("Payment outcome unknown; recovery will re-check");
                    count("pending");
                }
            }
            return o;
        });
    }

    private PurchaseOrder refundIfRequired(PurchaseOrder o) {
        if (o.getStatus() != PurchaseOrder.Status.REFUND_REQUIRED) return o;
        try {
            gateway.refund(o.getPaymentRef());                       // outside any transaction; idempotent
        } catch (RuntimeException e) {
            log.warn("Refund failed for order {}, recovery will retry: {}", o.getId(), e.getMessage());
            return o;
        }
        return tx.execute(status -> {
            PurchaseOrder locked = orders.lockById(o.getId()).orElseThrow();
            if (locked.getStatus() != PurchaseOrder.Status.REFUND_REQUIRED) return locked;
            locked.markRefunded();
            outbox.append(locked.getId(), "OrderRefunded", Map.of("orderId", locked.getId()));
            count("refunded");
            return locked;
        });
    }

    /** Recovery: finish orders stuck in PAYMENT_PENDING or REFUND_REQUIRED. Public for tests. */
    public int recoverBatch(Instant now) {
        List<UUID> ids = orders.findUnsettledIds(now.minus(props.pendingGrace()), 100);
        for (UUID id : ids) {
            PurchaseOrder o = orders.findById(id).orElse(null);
            if (o == null) continue;
            if (o.getStatus() == PurchaseOrder.Status.PAYMENT_PENDING) {
                o = settle(id, chargeSafely(o));      // same paymentRef: the provider answers, it doesn't re-charge
            }
            refundIfRequired(o);
        }
        return ids.size();
    }

    public PurchaseOrder get(UUID id) {
        return orders.findById(id).orElseThrow(() -> new NotFoundException("Unknown order: " + id));
    }

    private void count(String outcome) {
        metrics.counter("flashsale.checkout", "outcome", outcome).increment();
    }
}
