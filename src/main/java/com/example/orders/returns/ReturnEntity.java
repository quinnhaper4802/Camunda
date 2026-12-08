package com.example.orders.returns;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A customer's return of a delivered order (the whole order). */
@Entity
@Table(name = "returns", indexes = @Index(name = "idx_returns_order", columnList = "orderId"))
public class ReturnEntity {

  @Id
  @Column(length = 64)
  private String returnId;

  @Column(nullable = false, length = 64)
  private String orderId;

  private Long processInstanceKey;

  @Column(nullable = false, length = 32)
  private String reason;

  @Column(length = 500)
  private String customerComment;

  // Stored as plain text (not a database enum type), so new statuses need no schema change
  @Enumerated(EnumType.STRING)
  @JdbcTypeCode(SqlTypes.VARCHAR)
  @Column(nullable = false, length = 16)
  private ReturnStatus status;

  @Column(length = 64)
  private String returnLabel;

  /** AS_NEW, USED or DAMAGED, from the inspection. */
  @Column(name = "item_condition", length = 16)
  private String condition;

  @Column(length = 500)
  private String inspectionNote;

  @Column(length = 64)
  private String refundId;

  @Column(precision = 14, scale = 2)
  private BigDecimal refundAmount;

  /** The part of refundAmount that went back on the gift card the order paid with. */
  @Column(precision = 14, scale = 2)
  private BigDecimal giftCardRefund;

  /** True once the items were put back in stock (makes "return-to-stock" idempotent). */
  @Column(nullable = false)
  private boolean restocked;

  @Column(length = 32)
  private String lastNotification;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected ReturnEntity() {}

  ReturnEntity(String returnId, String orderId, String reason, String customerComment) {
    this.returnId = returnId;
    this.orderId = orderId;
    this.reason = reason;
    this.customerComment = customerComment;
    this.status = ReturnStatus.REQUESTED;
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

  public String getReturnId() { return returnId; }
  public String getOrderId() { return orderId; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getReason() { return reason; }
  public String getCustomerComment() { return customerComment; }
  public ReturnStatus getStatus() { return status; }
  public String getReturnLabel() { return returnLabel; }
  public String getCondition() { return condition; }
  public String getInspectionNote() { return inspectionNote; }
  public String getRefundId() { return refundId; }
  public BigDecimal getRefundAmount() { return refundAmount; }
  public BigDecimal getGiftCardRefund() { return giftCardRefund; }
  public boolean isRestocked() { return restocked; }
  public String getLastNotification() { return lastNotification; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }

  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setStatus(ReturnStatus status) { this.status = status; }
  void setReturnLabel(String returnLabel) { this.returnLabel = returnLabel; }
  void setCondition(String condition) { this.condition = condition; }
  void setInspectionNote(String inspectionNote) { this.inspectionNote = inspectionNote; }
  void setRefundId(String refundId) { this.refundId = refundId; }
  void setRefundAmount(BigDecimal refundAmount) { this.refundAmount = refundAmount; }
  void setGiftCardRefund(BigDecimal giftCardRefund) { this.giftCardRefund = giftCardRefund; }
  void setRestocked(boolean restocked) { this.restocked = restocked; }
  void setLastNotification(String lastNotification) { this.lastNotification = lastNotification; }
}
