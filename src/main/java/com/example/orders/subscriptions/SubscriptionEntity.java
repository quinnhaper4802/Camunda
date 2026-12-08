package com.example.orders.subscriptions;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** A customer's subscription: the same order, placed again every interval. */
@Entity
@Table(name = "subscriptions")
public class SubscriptionEntity {

  @Id
  @Column(length = 64)
  private String subscriptionId;

  @Column(nullable = false, length = 200)
  private String customerEmail;

  @Column(nullable = false, length = 32)
  private String customerTier;

  /** The order lines as JSON: [{"sku": "...", "quantity": n}]. */
  @Column(nullable = false, length = 4000)
  private String itemsJson;

  /** What each order costs before promotions. */
  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  @Column(nullable = false, length = 40)
  private String paymentMethod;

  /** ISO-8601 duration between deliveries, e.g. P7D ("interval" is a reserved word in SQL). */
  @Column(name = "delivery_interval", nullable = false, length = 32)
  private String interval;

  /** Number of orders to place in total; null = until cancelled. */
  private Integer maxDeliveries;

  /** ACTIVE, PAUSED, CANCELLED, COMPLETED or STOPPED (plain text, no schema change for new ones). */
  @Column(nullable = false, length = 16)
  private String status;

  /** A customer request (SKIP, PAUSE, RESUME, CANCEL) sent to the process and not applied yet. */
  @Column(length = 16)
  private String pendingAction;

  /** When the next order is placed (the process's timer date). */
  private Instant nextDeliveryAt;

  /** Orders started so far (each one is an order-process instance). */
  @Column(nullable = false)
  private int ordersPlaced;

  /** Of those, how many were delivered. */
  @Column(nullable = false)
  private int ordersDelivered;

  /** Orders in a row that didn't go through (out of stock, card declined, ...). */
  @Column(nullable = false)
  private int consecutiveFailures;

  /** The order started by "Prepare order" whose result isn't recorded yet. */
  @Column(length = 64)
  private String pendingOrderId;

  @Column(length = 64)
  private String lastOrderId;

  private Long processInstanceKey;

  @Column(nullable = false)
  private Instant createdAt;

  private Instant endedAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected SubscriptionEntity() {}

  SubscriptionEntity(String subscriptionId, String customerEmail, String customerTier, String itemsJson,
      BigDecimal amount, String paymentMethod, String interval, Integer maxDeliveries) {
    this.subscriptionId = subscriptionId;
    this.customerEmail = customerEmail;
    this.customerTier = customerTier;
    this.itemsJson = itemsJson;
    this.amount = amount;
    this.paymentMethod = paymentMethod;
    this.interval = interval;
    this.maxDeliveries = maxDeliveries;
    this.status = SubscriptionStatus.ACTIVE;
  }

  @PrePersist
  void created() {
    createdAt = Instant.now();
    updatedAt = createdAt;
    if (nextDeliveryAt == null) {
      nextDeliveryAt = createdAt; // the first order is placed right away
    }
  }

  @PreUpdate
  void touch() {
    updatedAt = Instant.now();
  }

  public String getSubscriptionId() { return subscriptionId; }
  public String getCustomerEmail() { return customerEmail; }
  public String getCustomerTier() { return customerTier; }
  public String getItemsJson() { return itemsJson; }
  public BigDecimal getAmount() { return amount; }
  public String getPaymentMethod() { return paymentMethod; }
  public String getInterval() { return interval; }
  public Integer getMaxDeliveries() { return maxDeliveries; }
  public String getStatus() { return status; }
  public String getPendingAction() { return pendingAction; }
  public Instant getNextDeliveryAt() { return nextDeliveryAt; }
  public int getOrdersPlaced() { return ordersPlaced; }
  public int getOrdersDelivered() { return ordersDelivered; }
  public int getConsecutiveFailures() { return consecutiveFailures; }
  public String getPendingOrderId() { return pendingOrderId; }
  public String getLastOrderId() { return lastOrderId; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getEndedAt() { return endedAt; }

  void setStatus(String status) { this.status = status; }
  void setPendingAction(String pendingAction) { this.pendingAction = pendingAction; }
  void setNextDeliveryAt(Instant nextDeliveryAt) { this.nextDeliveryAt = nextDeliveryAt; }
  void setOrdersPlaced(int ordersPlaced) { this.ordersPlaced = ordersPlaced; }
  void setOrdersDelivered(int ordersDelivered) { this.ordersDelivered = ordersDelivered; }
  void setConsecutiveFailures(int consecutiveFailures) { this.consecutiveFailures = consecutiveFailures; }
  void setPendingOrderId(String pendingOrderId) { this.pendingOrderId = pendingOrderId; }
  void setLastOrderId(String lastOrderId) { this.lastOrderId = lastOrderId; }
  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setEndedAt(Instant endedAt) { this.endedAt = endedAt; }
}
