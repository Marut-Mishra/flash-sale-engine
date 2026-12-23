package dev.marut.flashsale.web;

import dev.marut.flashsale.checkout.CheckoutService;
import dev.marut.flashsale.checkout.PurchaseOrder;
import dev.marut.flashsale.outbox.OutboxEvent;
import dev.marut.flashsale.outbox.OutboxRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
public class CheckoutController {

    private final CheckoutService checkout;
    private final OutboxRepository outbox;

    public CheckoutController(CheckoutService checkout, OutboxRepository outbox) {
        this.checkout = checkout;
        this.outbox = outbox;
    }

    public record OrderView(UUID id, UUID reservationId, long amountPaise, PurchaseOrder.Status status,
                            int attempts, String lastError, Instant updatedAt) {
        static OrderView of(PurchaseOrder o) {
            return new OrderView(o.getId(), o.getReservationId(), o.getAmountPaise(), o.getStatus(),
                    o.getAttempts(), o.getLastError(), o.getUpdatedAt());
        }
    }

    public record EventView(String type, String payload, Instant publishedAt) {
        static EventView of(OutboxEvent e) { return new EventView(e.getType(), e.getPayload(), e.getPublishedAt()); }
    }

    /** 200 PAID / REFUNDED · 202 PAYMENT_PENDING (poll the order) · 402 FAILED (payment declined). Idempotent. */
    @PostMapping("/api/v1/reservations/{id}/checkout")
    public ResponseEntity<OrderView> checkout(@PathVariable UUID id) {
        PurchaseOrder o = checkout.checkout(id);
        HttpStatus status = switch (o.getStatus()) {
            case PAYMENT_PENDING, REFUND_REQUIRED -> HttpStatus.ACCEPTED;
            case FAILED -> HttpStatus.PAYMENT_REQUIRED;
            case PAID, REFUNDED -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).body(OrderView.of(o));
    }

    @GetMapping("/api/v1/orders/{id}")
    public OrderView order(@PathVariable UUID id) {
        return OrderView.of(checkout.get(id));
    }

    /** The order's event history from the outbox, oldest first. */
    @GetMapping("/api/v1/orders/{id}/events")
    public List<EventView> events(@PathVariable UUID id) {
        return outbox.findByAggregateIdOrderByCreatedAt(id).stream().map(EventView::of).toList();
    }
}
