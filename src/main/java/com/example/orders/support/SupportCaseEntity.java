package com.example.orders.support;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

/** A customer's complaint about an order, handled in the ad-hoc sub-process of support-case. */
@Entity
@Table(name = "support_cases", indexes = @Index(name = "idx_support_cases_order", columnList = "orderId"))
public class SupportCaseEntity {

  /** OPEN: steps can be started. CLOSING: "Close case" was started. CLOSED: the case is done. */
  public static final String OPEN = "OPEN";
  public static final String CLOSING = "CLOSING";
  public static final String CLOSED = "CLOSED";

  /** Who picks the steps: a PERSON in the dashboard (support-case) or CLAUDE (support-case-ai). */
  public static final String PERSON = "PERSON";
  public static final String CLAUDE = "CLAUDE";

  /** PERSON or CLAUDE; null in cases from before Claude could handle them, which means PERSON. */
  @Column(length = 16)
  private String handler;

  @Id
  @Column(length = 64)
  private String caseId;

  @Column(nullable = false, length = 64)
  private String orderId;

  @Column(length = 254)
  private String customerEmail;

  private Long processInstanceKey;

  /** DAMAGED_ITEM, LATE_DELIVERY, WRONG_ITEM, BILLING or OTHER. */
  @Column(nullable = false, length = 32)
  private String topic;

  @Column(nullable = false, length = 500)
  private String description;

  @Column(nullable = false, length = 16)
  private String status;

  @Column(length = 500)
  private String resolution;

  @Column(length = 32)
  private String lastNotification;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  private Instant closedAt;

  @Version
  private long version;

  protected SupportCaseEntity() {}

  SupportCaseEntity(String caseId, String orderId, String customerEmail, String topic, String description) {
    this.caseId = caseId;
    this.orderId = orderId;
    this.customerEmail = customerEmail;
    this.topic = topic;
    this.description = description;
    this.status = OPEN;
    this.handler = PERSON;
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

  public String getCaseId() { return caseId; }
  public String getOrderId() { return orderId; }
  public String getCustomerEmail() { return customerEmail; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getTopic() { return topic; }
  public String getDescription() { return description; }
  public String getStatus() { return status; }
  public String getResolution() { return resolution; }
  public String getLastNotification() { return lastNotification; }
  public String getHandler() { return handler == null ? PERSON : handler; }
  public boolean isHandledByClaude() { return CLAUDE.equals(handler); }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
  public Instant getClosedAt() { return closedAt; }

  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setStatus(String status) { this.status = status; }
  void setResolution(String resolution) { this.resolution = resolution; }
  void setLastNotification(String lastNotification) { this.lastNotification = lastNotification; }
  void setClosedAt(Instant closedAt) { this.closedAt = closedAt; }
  void setHandler(String handler) { this.handler = handler; }
}
