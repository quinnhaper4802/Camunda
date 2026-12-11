package com.example.orders.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** One change of a product's stock, written in the same transaction as the change. Never updated or deleted. */
@Entity
@Table(name = "stock_movements", indexes = @Index(name = "idx_stock_movements_sku", columnList = "sku, id"))
public class StockMovementEntity {

  public enum Kind {
    /** The product was created with this stock. */
    CREATED,
    /** An order took it off the shelf. */
    RESERVED,
    /** An order that didn't go through put it back. */
    RELEASED,
    /** A returned item that can be sold again. */
    RETURNED,
    /** The supplier delivered a purchase order. */
    DELIVERED,
    /** Somebody typed another number. */
    CORRECTED,
    /** A recall took what was on the shelf. */
    QUARANTINED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 64)
  private String sku;

  /** The kind as text: an enum column would refuse kinds that are added later. */
  @Column(nullable = false, length = 20)
  private String kind;

  @Column(nullable = false)
  private int stockBefore;

  @Column(nullable = false)
  private int stockAfter;

  /** Units that went to quarantine, not to the shelf. */
  @Column(nullable = false)
  private int quarantined;

  /** The order or purchase order, or who corrected it. */
  @Column(length = 64)
  private String reference;

  @Column(nullable = false)
  private Instant at;

  protected StockMovementEntity() {}

  StockMovementEntity(String sku, Kind kind, int stockBefore, int stockAfter, int quarantined, String reference) {
    this.sku = sku;
    this.kind = kind.name();
    this.stockBefore = stockBefore;
    this.stockAfter = stockAfter;
    this.quarantined = quarantined;
    this.reference = reference;
    this.at = Instant.now();
  }

  public Long getId() { return id; }
  public String getSku() { return sku; }
  public String getKind() { return kind; }
  public int getStockBefore() { return stockBefore; }
  public int getStockAfter() { return stockAfter; }
  public int getQuarantined() { return quarantined; }
  public String getReference() { return reference; }
  public Instant getAt() { return at; }
}
