package dev.marut.flashsale.web;

import dev.marut.flashsale.gate.StockGate;
import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.reservation.NotFoundException;
import dev.marut.flashsale.reservation.Reservation;
import dev.marut.flashsale.reservation.ReservationRepository;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final InventoryRepository inventory;
    private final ReservationRepository reservations;
    private final StockGate gate;

    public InventoryController(InventoryRepository inventory, ReservationRepository reservations, StockGate gate) {
        this.gate = gate;
        this.inventory = inventory;
        this.reservations = reservations;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Dtos.InventoryView create(@Valid @RequestBody Dtos.CreateInventory req) {
        if (inventory.existsById(req.sku())) throw new IllegalStateException("SKU already exists: " + req.sku());
        Inventory saved = inventory.save(Inventory.create(req.sku(), req.name(), req.total(),
                req.pricePaise() != null ? req.pricePaise() : Inventory.DEFAULT_PRICE_PAISE));
        gate.set(saved.getSku(), saved.getAvailable());   // warm the Redis counter before the sale opens
        return Dtos.InventoryView.of(saved);
    }

    @GetMapping("/{sku}")
    public Dtos.InventoryView get(@PathVariable String sku) {
        return inventory.findById(sku).map(Dtos.InventoryView::of)
                .orElseThrow(() -> new NotFoundException("Unknown SKU: " + sku));
    }

    /**
     * Ground truth after a sale, read from the database: how many units are on the shelf, held or sold,
     * and whether stock is conserved. The k6 benchmark fails the run if `oversold` or `!conserved`.
     */
    @GetMapping("/{sku}/stats")
    public Dtos.InventoryStats stats(@PathVariable String sku) {
        Inventory i = inventory.findById(sku).orElseThrow(() -> new NotFoundException("Unknown SKU: " + sku));
        long held = reservations.sumQuantity(sku, List.of(Reservation.Status.HELD));
        long confirmed = reservations.sumQuantity(sku, List.of(Reservation.Status.CONFIRMED));
        long live = held + confirmed;
        return new Dtos.InventoryStats(sku, i.getTotal(), i.getAvailable(), held, confirmed,
                live > i.getTotal(), i.getAvailable() + live == i.getTotal());
    }
}
