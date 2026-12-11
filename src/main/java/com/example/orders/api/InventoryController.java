package com.example.orders.api;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.inventory.RestockTrigger;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Inventory API (HTTP Basic auth).
 *
 * <ul>
 *   <li>GET /inventory: all products with stock, reserved units and status</li>
 *   <li>GET /inventory/{sku}: one product</li>
 *   <li>PUT /inventory/{sku}: create a product or correct its stock and reorder settings
 *       (409 for a recalled product, except a name change)</li>
 *   <li>GET /inventory/{sku}/movements: every change of its stock, the last one first</li>
 *   <li>POST /inventory/{sku}/restock: start restock-process now (LowStock message)</li>
 * </ul>
 */
@Validated
@RestController
@RequestMapping("/inventory")
public class InventoryController {

  static final String SKU_PATTERN = "[A-Za-z0-9][A-Za-z0-9-]{0,63}";

  /** Body of PUT /inventory/{sku}. */
  public record ProductRequest(
      @NotBlank @Size(max = 120) String name,
      @Min(0) @Max(1_000_000) int stock,
      @Min(0) @Max(1_000_000) int reorderLevel,
      @Min(0) @Max(1_000_000) int reorderQuantity) {}

  private final InventoryService inventory;
  private final RestockTrigger restock;

  public InventoryController(InventoryService inventory, RestockTrigger restock) {
    this.inventory = inventory;
    this.restock = restock;
  }

  @GetMapping
  public List<ProductView> products() {
    return inventory.products();
  }

  @GetMapping("/{sku}")
  public ProductView product(@PathVariable @Pattern(regexp = SKU_PATTERN) String sku) {
    return inventory.product(sku);
  }

  @PutMapping("/{sku}")
  public ProductView save(@PathVariable @Pattern(regexp = SKU_PATTERN) String sku,
      @Valid @RequestBody ProductRequest request, Principal user) {
    return inventory.save(sku, request.name().trim(), request.stock(), request.reorderLevel(),
        request.reorderQuantity(), user == null ? null : user.getName());
  }

  /** Every change of the product's stock, the last one first. */
  @GetMapping("/{sku}/movements")
  public InventoryService.Movements movements(@PathVariable @Pattern(regexp = SKU_PATTERN) String sku,
      @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
    return inventory.movements(sku, limit);
  }

  @PostMapping("/{sku}/restock")
  public ResponseEntity<Map<String, Object>> restock(@PathVariable @Pattern(regexp = SKU_PATTERN) String sku) {
    inventory.requestRestock(sku); // 404 if unknown, 409 if discontinued
    try {
      long messageKey = restock.requestRestock(sku, "manual");
      return ResponseEntity.accepted().body(Map.of("sku", sku, "messageKey", messageKey));
    } catch (RuntimeException e) {
      inventory.clearRestockRequest(sku);
      throw e;
    }
  }
}
