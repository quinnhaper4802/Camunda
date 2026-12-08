package com.example.orders.suppliers;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

/**
 * A request for quotes (RFQ): one per restock. Status OPEN (asking the suppliers), CLOSED (quotes
 * collected), ORDERED (a purchase order went to the chosen supplier) or NO_QUOTE (nobody answered
 * in time).
 */
@Entity
@Table(name = "rfqs")
public class RfqEntity {

  public static final String OPEN = "OPEN";
  public static final String CLOSED = "CLOSED";
  public static final String ORDERED = "ORDERED";
  public static final String NO_QUOTE = "NO_QUOTE";

  @Id
  @Column(length = 32)
  private String rfqId;

  @Column(nullable = false, length = 64)
  private String sku;

  private int quantity;

  private int quotesNeeded;

  @Column(nullable = false, length = 16)
  private String status;

  /** What mattered for the choice (DMN "supplier-choice"): FASTEST or CHEAPEST, and why. */
  @Column(length = 16)
  private String strategy;

  @Column(length = 200)
  private String reason;

  @Column(length = 16)
  private String chosenSupplier;

  @Column(length = 32)
  private String purchaseOrderId;

  @Column(nullable = false)
  private Instant createdAt;

  private Instant closedAt;

  @Version
  private long version;

  protected RfqEntity() {}

  RfqEntity(String rfqId, String sku, int quantity, int quotesNeeded) {
    this.rfqId = rfqId;
    this.sku = sku;
    this.quantity = quantity;
    this.quotesNeeded = quotesNeeded;
    this.status = OPEN;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
  }

  public String getRfqId() { return rfqId; }
  public String getSku() { return sku; }
  public int getQuantity() { return quantity; }
  public int getQuotesNeeded() { return quotesNeeded; }
  public String getStatus() { return status; }
  public String getStrategy() { return strategy; }
  public String getReason() { return reason; }
  public String getChosenSupplier() { return chosenSupplier; }
  public String getPurchaseOrderId() { return purchaseOrderId; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getClosedAt() { return closedAt; }

  void close() {
    if (OPEN.equals(status)) {
      status = CLOSED;
      closedAt = Instant.now();
    }
  }

  void order(String supplier, String strategy, String reason, String purchaseOrderId) {
    this.chosenSupplier = supplier;
    this.strategy = strategy;
    this.reason = reason;
    this.purchaseOrderId = purchaseOrderId;
    this.status = ORDERED;
  }

  void noQuote() {
    this.status = NO_QUOTE;
  }
}
