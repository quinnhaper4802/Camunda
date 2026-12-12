package com.example.orders.scheduled;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

/** An order to be placed later (scheduled-order process). */
@Entity
@Table(name = "scheduled_orders")
public class ScheduledOrderEntity {

  public enum Status { SCHEDULED, PLACED, REFUSED, CANCELLED }

  @Id
  @Column(length = 20)
  private String scheduleId;

  @Column(nullable = false, length = 200)
  private String customerEmail;

  @Column(nullable = false, precision = 12, scale = 2)
  private BigDecimal amount;

  /** The order as it was sent (OrderRequest as JSON): placed exactly like this at placeAt. */
  @Column(nullable = false, length = 20000)
  private String request;

  @Column(nullable = false)
  private Instant placeAt;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 12)
  private Status status;

  /** Chosen before placing, so a retried job places the same order once. */
  @Column(length = 20)
  private String orderId;

  @Column(length = 300)
  private String reason;

  private Long processInstanceKey;

  @Column(length = 64)
  private String createdBy;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  protected ScheduledOrderEntity() {}

  ScheduledOrderEntity(String scheduleId, String customerEmail, BigDecimal amount, String request, Instant placeAt,
      String createdBy, Instant now) {
    this.scheduleId = scheduleId;
    this.customerEmail = customerEmail;
    this.amount = amount;
    this.request = request;
    this.placeAt = placeAt;
    this.createdBy = createdBy;
    this.status = Status.SCHEDULED;
    this.createdAt = now;
    this.updatedAt = now;
  }

  void started(long key) { this.processInstanceKey = key; }
  void orderId(String orderId, Instant now) { this.orderId = orderId; this.updatedAt = now; }
  void end(Status status, String reason, Instant now) {
    this.status = status;
    this.reason = reason == null || reason.length() <= 300 ? reason : reason.substring(0, 300);
    this.updatedAt = now;
  }

  public String getScheduleId() { return scheduleId; }
  public String getCustomerEmail() { return customerEmail; }
  public BigDecimal getAmount() { return amount; }
  public String getRequest() { return request; }
  public Instant getPlaceAt() { return placeAt; }
  public Status getStatus() { return status; }
  public String getOrderId() { return orderId; }
  public String getReason() { return reason; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getCreatedBy() { return createdBy; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
}
