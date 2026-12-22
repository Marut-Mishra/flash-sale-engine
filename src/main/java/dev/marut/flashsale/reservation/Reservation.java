package dev.marut.flashsale.reservation;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

/**
 * <pre>
 *  HELD ──confirm (before expires_at)──▶ CONFIRMED
 *   │
 *   ├──cancel────────────────────────▶ CANCELLED  (stock returned)
 *   └──expires_at passes (sweeper)───▶ EXPIRED    (stock returned)
 * </pre>
 */
@Entity
@Table(name = "reservations")
public class Reservation {

    public enum Status { HELD, CONFIRMED, CANCELLED, EXPIRED }

    @Id
    private UUID id;

    @Column(nullable = false)
    private String sku;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(nullable = false)
    private int quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "idempotency_key", unique = true)
    private String idempotencyKey;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    protected Reservation() { }

    public static Reservation held(String sku, String userId, int quantity, String idempotencyKey, Instant expiresAt) {
        Reservation r = new Reservation();
        r.id = UUID.randomUUID();
        r.sku = sku;
        r.userId = userId;
        r.quantity = quantity;
        r.status = Status.HELD;
        r.idempotencyKey = idempotencyKey;
        r.expiresAt = expiresAt;
        r.createdAt = Instant.now();
        return r;
    }

    void cancel(Instant at) { requireHeld(); status = Status.CANCELLED; endedAt = at; }

    void expire(Instant at) { requireHeld(); status = Status.EXPIRED; endedAt = at; }

    private void requireHeld() {
        if (status != Status.HELD) throw new IllegalStateException("Reservation " + id + " is " + status + ", not HELD");
    }

    public UUID getId() { return id; }
    public String getSku() { return sku; }
    public String getUserId() { return userId; }
    public int getQuantity() { return quantity; }
    public Status getStatus() { return status; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getConfirmedAt() { return confirmedAt; }
}
