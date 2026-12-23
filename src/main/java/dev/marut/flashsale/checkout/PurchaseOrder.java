package dev.marut.flashsale.checkout;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

/**
 * Named PurchaseOrder because ORDER is a reserved word in JPQL.
 * <pre>
 *  PAYMENT_PENDING ──charge ok + hold confirmed──▶ PAID
 *        │  │
 *        │  ├──charge declined──▶ FAILED          (compensation: hold cancelled, stock returned)
 *        │  └──charge ok, but hold already ended──▶ REFUND_REQUIRED ──refund──▶ REFUNDED
 *        └──outcome unknown (timeout)──▶ stays PENDING; recovery re-asks the provider
 * </pre>
 */
@Entity(name = "PurchaseOrder")
@Table(name = "orders")
public class PurchaseOrder {

    public enum Status { PAYMENT_PENDING, PAID, FAILED, REFUND_REQUIRED, REFUNDED }

    @Id
    private UUID id;

    @Column(name = "reservation_id", nullable = false, unique = true)
    private UUID reservationId;

    @Column(name = "payment_ref", nullable = false, unique = true)
    private String paymentRef;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PurchaseOrder() { }

    static PurchaseOrder pending(UUID reservationId, long amountPaise) {
        PurchaseOrder o = new PurchaseOrder();
        o.id = UUID.randomUUID();
        o.reservationId = reservationId;
        o.paymentRef = "pay_" + o.id;          // our idempotency key at the provider
        o.amountPaise = amountPaise;
        o.status = Status.PAYMENT_PENDING;
        o.createdAt = Instant.now();
        o.updatedAt = o.createdAt;
        return o;
    }

    void markPaid()                    { move(Status.PAID, null); }
    void markFailed(String why)        { move(Status.FAILED, why); }
    void markRefundRequired(String why){ move(Status.REFUND_REQUIRED, why); }
    void markRefunded()                { move(Status.REFUNDED, lastError); }

    void recordUnknown(String why) {
        attempts++;
        lastError = why;
        updatedAt = Instant.now();
    }

    private void move(Status to, String why) {
        status = to;
        attempts++;
        lastError = why;
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getReservationId() { return reservationId; }
    public String getPaymentRef() { return paymentRef; }
    public long getAmountPaise() { return amountPaise; }
    public Status getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
