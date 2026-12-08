package com.example.orders.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** One order. The process instance owns the flow; this table is the business record. */
@Entity
@Table(name = "orders")
public class OrderEntity {

  @Id
  @Column(length = 64)
  private String orderId;

  private Long processInstanceKey;

  @Column(nullable = false, length = 16)
  private String source;

  @Column(nullable = false)
  private String customerEmail;

  @Column(nullable = false, length = 32)
  private String customerTier;

  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  @Column(precision = 14, scale = 2)
  private BigDecimal amountUsd;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 32)
  private OrderStatus status;

  private String transactionId;
  private String refundId;
  private String trackingNumber;
  private String lastNotification;

  /** When the order was delivered (status COMPLETED); starts the return window. */
  private Instant completedAt;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  /** Optimistic locking: concurrent updates fail and the job is retried instead of losing data. */
  @Version
  private long version;

  protected OrderEntity() {}

  public OrderEntity(String orderId, String source, String customerEmail, String customerTier,
      BigDecimal amount) {
    this.orderId = orderId;
    this.source = source;
    this.customerEmail = customerEmail;
    this.customerTier = customerTier;
    this.amount = amount;
    this.status = OrderStatus.RECEIVED;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
    updatedAt = createdAt;
  }

  @PreUpdate
  void onUpdate() {
    updatedAt = Instant.now();
  }

  public String getOrderId() { return orderId; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getSource() { return source; }
  public String getCustomerEmail() { return customerEmail; }
  public String getCustomerTier() { return customerTier; }
  public BigDecimal getAmount() { return amount; }
  public BigDecimal getAmountUsd() { return amountUsd; }
  public OrderStatus getStatus() { return status; }
  public String getTransactionId() { return transactionId; }
  public String getRefundId() { return refundId; }
  public String getTrackingNumber() { return trackingNumber; }
  public String getLastNotification() { return lastNotification; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
  public Instant getCompletedAt() { return completedAt; }

  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setAmountUsd(BigDecimal amountUsd) { this.amountUsd = amountUsd; }
  void setStatus(OrderStatus status) { this.status = status; }
  void setTransactionId(String transactionId) { this.transactionId = transactionId; }
  void setRefundId(String refundId) { this.refundId = refundId; }
  void setTrackingNumber(String trackingNumber) { this.trackingNumber = trackingNumber; }
  void setLastNotification(String lastNotification) { this.lastNotification = lastNotification; }
  void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
}
