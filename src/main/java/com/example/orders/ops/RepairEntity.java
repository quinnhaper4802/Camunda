package com.example.orders.ops;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;

/** One thing an operator did to a running process instance: the operator log. */
@Entity
@Table(name = "repairs", indexes = @Index(name = "idx_repairs_order", columnList = "orderId"))
public class RepairEntity {

  @Id
  @Column(length = 64)
  private String repairId;

  /** Null for instances that don't belong to an order (e.g. a restock). */
  @Column(length = 64)
  private String orderId;

  @Column(nullable = false, length = 32)
  private String processId;

  @Column(nullable = false)
  private long processInstanceKey;

  @Column(nullable = false, length = 32)
  private String action;

  @Column(nullable = false, length = 500)
  private String detail;

  @Column(nullable = false, length = 64)
  private String operator;

  @Column(nullable = false)
  private Instant createdAt;

  protected RepairEntity() {}

  public RepairEntity(String repairId, String orderId, String processId, long processInstanceKey, String action,
      String detail, String operator) {
    this.repairId = repairId;
    this.orderId = orderId;
    this.processId = processId;
    this.processInstanceKey = processInstanceKey;
    this.action = action;
    this.detail = detail.length() > 500 ? detail.substring(0, 497) + "..." : detail;
    this.operator = operator;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
  }

  public String getRepairId() { return repairId; }
  public String getOrderId() { return orderId; }
  public String getProcessId() { return processId; }
  public long getProcessInstanceKey() { return processInstanceKey; }
  public String getAction() { return action; }
  public String getDetail() { return detail; }
  public String getOperator() { return operator; }
  public Instant getCreatedAt() { return createdAt; }
}
