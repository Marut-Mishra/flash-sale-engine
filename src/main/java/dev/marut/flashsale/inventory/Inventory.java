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
    @Column(name = "price_paise", nullable = false)
    private long pricePaise;

    @Version
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Inventory() { }

    public static final long DEFAULT_PRICE_PAISE = 999_900;   // ₹9,999.00

    public static Inventory create(String sku, String name, int total) {
        return create(sku, name, total, DEFAULT_PRICE_PAISE);
    }

    public static Inventory create(String sku, String name, int total, long pricePaise) {
        Inventory i = new Inventory();
        i.pricePaise = pricePaise;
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
    public long getPricePaise() { return pricePaise; }
}
