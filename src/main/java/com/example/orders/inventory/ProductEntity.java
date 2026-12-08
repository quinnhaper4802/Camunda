package com.example.orders.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

/** A product in the warehouse and how many units are on the shelf. */
@Entity
@Table(name = "products")
public class ProductEntity {

  @Id
  @Column(length = 64)
  private String sku;

  @Column(nullable = false, length = 120)
  private String name;

  /** Units on the shelf that are not reserved by any order. */
  @Column(nullable = false)
  private int stock;

  /** When stock falls to this level or below, a restock starts automatically. */
  @Column(nullable = false)
  private int reorderLevel;

  /** Units ordered from the supplier per restock; 0 = discontinued, never restocked. */
  @Column(nullable = false)
  private int reorderQuantity;

  /** True while a restock-process instance for this product is running. */
  @Column(nullable = false)
  private boolean restockRequested;

  /** Purchase order whose delivery was booked last (makes "add stock" idempotent). */
  @Column(length = 64)
  private String lastPurchaseOrderId;

  /** True once the product was recalled: it can't be sold or restocked any more (null = false). */
  private Boolean recalled;

  /** Recalled units taken off the shelf or sent back; never sold again (null = 0). */
  private Integer quarantined;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected ProductEntity() {}

  public ProductEntity(String sku, String name, int stock, int reorderLevel, int reorderQuantity) {
    this.sku = sku;
    this.name = name;
    this.stock = stock;
    this.reorderLevel = reorderLevel;
    this.reorderQuantity = reorderQuantity;
  }

  @PrePersist
  @PreUpdate
  void touch() {
    updatedAt = Instant.now();
  }

  public String getSku() { return sku; }
  public String getName() { return name; }
  public int getStock() { return stock; }
  public int getReorderLevel() { return reorderLevel; }
  public int getReorderQuantity() { return reorderQuantity; }
  public boolean isRestockRequested() { return restockRequested; }
  public String getLastPurchaseOrderId() { return lastPurchaseOrderId; }
  public Instant getUpdatedAt() { return updatedAt; }

  public boolean isDiscontinued() { return reorderQuantity == 0; }
  public boolean isRecalled() { return Boolean.TRUE.equals(recalled); }
  public int getQuarantined() { return quarantined == null ? 0 : quarantined; }

  void setName(String name) { this.name = name; }
  void setStock(int stock) { this.stock = stock; }
  void setReorderLevel(int reorderLevel) { this.reorderLevel = reorderLevel; }
  void setReorderQuantity(int reorderQuantity) { this.reorderQuantity = reorderQuantity; }
  void setRestockRequested(boolean restockRequested) { this.restockRequested = restockRequested; }
  void setLastPurchaseOrderId(String lastPurchaseOrderId) { this.lastPurchaseOrderId = lastPurchaseOrderId; }
  void setRecalled(boolean recalled) { this.recalled = recalled; }
  void addQuarantined(int units) { this.quarantined = getQuarantined() + units; }
}
