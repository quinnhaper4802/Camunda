package com.example.orders.recall;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

/** A product recall. A SKU can be recalled once; the recall-process instance does the work. */
@Entity
@Table(name = "recalls")
public class RecallEntity {

  public static final String IN_PROGRESS = "IN_PROGRESS";
  public static final String COMPLETED = "COMPLETED";

  @Id
  @Column(length = 64)
  private String recallId;

  @Column(nullable = false, unique = true, length = 64)
  private String sku;

  @Column(nullable = false, length = 120)
  private String productName;

  @Column(nullable = false, length = 300)
  private String reason;

  /** IN_PROGRESS or COMPLETED (plain text, so new statuses need no schema change). */
  @Column(nullable = false, length = 16)
  private String status;

  private Long processInstanceKey;

  /** Units taken off the shelf by "Quarantine shelf stock" (null until that step ran). */
  private Integer quarantinedUnits;

  /** Delivered orders found by "Find delivered orders" (null until that step ran). */
  private Integer deliveredOrders;

  @Column(nullable = false)
  private Instant createdAt;

  private Instant completedAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected RecallEntity() {}

  RecallEntity(String recallId, String sku, String productName, String reason) {
    this.recallId = recallId;
    this.sku = sku;
    this.productName = productName;
    this.reason = reason;
    this.status = IN_PROGRESS;
  }

  @PrePersist
  void created() {
    createdAt = Instant.now();
    updatedAt = createdAt;
  }

  @PreUpdate
  void touch() {
    updatedAt = Instant.now();
  }

  public String getRecallId() { return recallId; }
  public String getSku() { return sku; }
  public String getProductName() { return productName; }
  public String getReason() { return reason; }
  public String getStatus() { return status; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public Integer getQuarantinedUnits() { return quarantinedUnits; }
  public Integer getDeliveredOrders() { return deliveredOrders; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getCompletedAt() { return completedAt; }

  void setStatus(String status) { this.status = status; }
  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setQuarantinedUnits(Integer quarantinedUnits) { this.quarantinedUnits = quarantinedUnits; }
  void setDeliveredOrders(Integer deliveredOrders) { this.deliveredOrders = deliveredOrders; }
  void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
}
