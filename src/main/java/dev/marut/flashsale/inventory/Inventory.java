package dev.marut.flashsale.inventory;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "inventory")
public class Inventory {

    @Id
    private String sku;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private int total;

    @Column(nullable = false)
    private int available;

    /** Optimistic-lock token. The native UPDATEs in InventoryRepository bump it too. */
    @Version
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Inventory() { }

    public static Inventory create(String sku, String name, int total) {
        Inventory i = new Inventory();
        i.sku = sku;
        i.name = name;
        i.total = total;
        i.available = total;
        i.updatedAt = Instant.now();
        return i;
    }

    /** In-memory decrement used by the PESSIMISTIC and OPTIMISTIC strategies. */
    public boolean tryTake(int quantity) {
        if (available < quantity) return false;
        available -= quantity;
        updatedAt = Instant.now();
        return true;
    }

    public String getSku() { return sku; }
    public String getName() { return name; }
    public int getTotal() { return total; }
    public int getAvailable() { return available; }
    public long getVersion() { return version; }
}
