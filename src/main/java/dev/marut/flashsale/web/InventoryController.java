package dev.marut.flashsale.web;

import dev.marut.flashsale.inventory.Inventory;
import dev.marut.flashsale.inventory.InventoryRepository;
import dev.marut.flashsale.reservation.NotFoundException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final InventoryRepository inventory;

    public InventoryController(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Dtos.InventoryView create(@Valid @RequestBody Dtos.CreateInventory req) {
        if (inventory.existsById(req.sku())) throw new IllegalStateException("SKU already exists: " + req.sku());
        return Dtos.InventoryView.of(inventory.save(Inventory.create(req.sku(), req.name(), req.total())));
    }

    @GetMapping("/{sku}")
    public Dtos.InventoryView get(@PathVariable String sku) {
        return inventory.findById(sku).map(Dtos.InventoryView::of)
                .orElseThrow(() -> new NotFoundException("Unknown SKU: " + sku));
    }
}
