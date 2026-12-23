package dev.marut.flashsale.web;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.reservation.Reservation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

public final class Dtos {
    private Dtos() { }

    public record CreateInventory(@NotBlank @Size(max = 64) String sku,
                                  @NotBlank @Size(max = 200) String name,
                                  @Min(0) @Max(10_000_000) int total,
                                  @Min(0) Long pricePaise) { }

    public record InventoryView(String sku, String name, int total, int available, long pricePaise) {
        static InventoryView of(Inventory i) {
            return new InventoryView(i.getSku(), i.getName(), i.getTotal(), i.getAvailable(), i.getPricePaise());
        }
    }

    public record CreateHold(@NotBlank @Size(max = 64) String sku,
                             @NotBlank @Size(max = 64) String userId,
                             @Min(1) @Max(5) int quantity) { }

    public record ReservationView(UUID id, String sku, String userId, int quantity,
                                  Reservation.Status status, Instant expiresAt, Instant confirmedAt) {
        static ReservationView of(Reservation r) {
            return new ReservationView(r.getId(), r.getSku(), r.getUserId(), r.getQuantity(),
                    r.getStatus(), r.getExpiresAt(), r.getConfirmedAt());
        }
    }

    public record InventoryStats(String sku, int total, int available, long held, long confirmed,
                                 boolean oversold, boolean conserved) { }
}
