package com.example.orders.webhooks;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/** One event for one endpoint: a webhook-delivery instance, however many attempts it takes. */
@Entity
@Table(name = "webhook_deliveries",
    uniqueConstraints = @UniqueConstraint(columnNames = {"endpointId", "notificationId"}),
    indexes = @Index(columnList = "createdAt"))
public class WebhookDeliveryEntity {

  public enum Status { PENDING, DELIVERED, FAILED }

  @Id
  @Column(length = 20)
  private String deliveryId;

  @Column(nullable = false, length = 16)
  private String endpointId;

  @Column(nullable = false, length = 32)
  private String notificationId;

  @Column(nullable = false, length = 40)
  private String event;

  @Column(nullable = false, length = 16)
  private String subjectType;

  @Column(nullable = false, length = 64)
  private String subjectId;

  /** The JSON body, the same in every attempt (so the signature is too). */
  @Column(nullable = false, length = 4000)
  private String payload;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 10)
  private Status status;

  @Column(nullable = false)
  private int attempts;

  private Integer lastStatusCode;

  @Column(length = 300)
  private String lastError;

  private Long processInstanceKey;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  private Instant deliveredAt;

  protected WebhookDeliveryEntity() {}

  WebhookDeliveryEntity(String deliveryId, String endpointId, String notificationId, String event, String subjectType,
      String subjectId, String payload, Instant now) {
    this.deliveryId = deliveryId;
    this.endpointId = endpointId;
    this.notificationId = notificationId;
    this.event = event;
    this.subjectType = subjectType;
    this.subjectId = subjectId;
    this.payload = payload;
    this.status = Status.PENDING;
    this.createdAt = now;
    this.updatedAt = now;
  }

  void started(long key) { this.processInstanceKey = key; }

  void attempted(Integer statusCode, String error, boolean delivered, Instant now) {
    this.attempts++;
    this.lastStatusCode = statusCode;
    this.lastError = error == null || error.length() <= 300 ? error : error.substring(0, 300);
    this.updatedAt = now;
    if (delivered) {
      this.status = Status.DELIVERED;
      this.deliveredAt = now;
    }
  }

  void gaveUp(Instant now) {
    this.status = Status.FAILED;
    this.updatedAt = now;
  }

  public String getDeliveryId() { return deliveryId; }
  public String getEndpointId() { return endpointId; }
  public String getNotificationId() { return notificationId; }
  public String getEvent() { return event; }
  public String getSubjectType() { return subjectType; }
  public String getSubjectId() { return subjectId; }
  public String getPayload() { return payload; }
  public Status getStatus() { return status; }
  public int getAttempts() { return attempts; }
  public Integer getLastStatusCode() { return lastStatusCode; }
  public String getLastError() { return lastError; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
  public Instant getDeliveredAt() { return deliveredAt; }
}
