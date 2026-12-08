package com.example.orders.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/**
 * The result of reserving one order line. One row per (order, line), so a retried
 * "reserve-stock" job finds its earlier result instead of taking stock twice.
 */
@Entity
@Table(name = "stock_reservations",
    uniqueConstraints = @UniqueConstraint(columnNames = {"orderId", "lineNo"}))
public class StockReservationEntity {

  public enum Status {
    /** Stock taken off the shelf for this order. */
    RESERVED,
    /** Not enough stock or unknown product: nothing was taken. */
    UNAVAILABLE,
    /** Put back on the shelf (order failed or was cancelled). */
    RELEASED,
    /** Left the warehouse with the shipment; can no longer be released. */
    COMMITTED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 64)
  private String orderId;

  /** Position of the item in the order (the multi-instance loopCounter, starting at 1). */
  @Column(nullable = false)
  private int lineNo;

  @Column(nullable = false, length = 64)
  private String sku;

  @Column(nullable = false)
  private int quantity;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  private Status status;

  @Column(length = 200)
  private String reason;

  @Column(nullable = false)
  private Instant updatedAt;

  protected StockReservationEntity() {}

  StockReservationEntity(String orderId, int lineNo, String sku, int quantity, Status status, String reason) {
    this.orderId = orderId;
    this.lineNo = lineNo;
    this.sku = sku;
    this.quantity = quantity;
    this.status = status;
    this.reason = reason;
  }

  @PrePersist
  @PreUpdate
  void touch() {
    updatedAt = Instant.now();
  }

  public String getOrderId() { return orderId; }
  public int getLineNo() { return lineNo; }
  public String getSku() { return sku; }
  public int getQuantity() { return quantity; }
  public Status getStatus() { return status; }
  public String getReason() { return reason; }
  public Instant getUpdatedAt() { return updatedAt; }

  void setStatus(Status status) { this.status = status; }
}
