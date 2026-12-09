package com.example.orders.support;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * One step a support agent started in a case: a refund, a replacement, a goodwill gift card, a
 * call back or closing the case. The API writes it as REQUESTED before it activates the matching
 * activity of the ad-hoc sub-process; the job worker (or, for the call, the agent) finishes it.
 */
@Entity
@Table(name = "support_actions", indexes = {
    @Index(name = "idx_support_actions_case", columnList = "caseId"),
    @Index(name = "idx_support_actions_order", columnList = "orderId")})
public class SupportActionEntity {

  public static final String REQUESTED = "REQUESTED";
  public static final String DONE = "DONE";
  public static final String REFUSED = "REFUSED";
  /** Still open when the case closed: Camunda cancelled the activity. */
  public static final String CANCELLED = "CANCELLED";

  @Id
  @Column(length = 64)
  private String actionId;

  @Column(nullable = false, length = 64)
  private String caseId;

  @Column(nullable = false, length = 64)
  private String orderId;

  @Column(nullable = false, length = 16)
  private String kind;

  @Column(nullable = false, length = 16)
  private String status;

  @Column(precision = 14, scale = 2)
  private BigDecimal amount;

  /** What the agent wrote when starting the step. */
  @Column(length = 500)
  private String note;

  /** What came of it: the refund id, tracking number, gift card code, call note or refusal reason. */
  @Column(length = 500)
  private String result;

  @Column(nullable = false)
  private Instant createdAt;

  private Instant finishedAt;

  protected SupportActionEntity() {}

  SupportActionEntity(String actionId, String caseId, String orderId, String kind, BigDecimal amount, String note) {
    this.actionId = actionId;
    this.caseId = caseId;
    this.orderId = orderId;
    this.kind = kind;
    this.amount = amount;
    this.note = note;
    this.status = REQUESTED;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
  }

  public String getActionId() { return actionId; }
  public String getCaseId() { return caseId; }
  public String getOrderId() { return orderId; }
  public String getKind() { return kind; }
  public String getStatus() { return status; }
  public BigDecimal getAmount() { return amount; }
  public String getNote() { return note; }
  public String getResult() { return result; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getFinishedAt() { return finishedAt; }

  boolean isRequested() { return REQUESTED.equals(status); }

  void finish(String status, String result) {
    this.status = status;
    this.result = result;
    this.finishedAt = Instant.now();
  }
}
