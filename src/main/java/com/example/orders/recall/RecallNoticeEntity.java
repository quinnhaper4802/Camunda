package com.example.orders.recall;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * The recall notice sent to the customer of one delivered order. The id is
 * "recallId/orderId", so a retried job finds the notice of the first attempt.
 */
@Entity
@Table(name = "recall_notices", indexes = @Index(name = "idx_recall_notices_recall", columnList = "recallId"))
public class RecallNoticeEntity {

  @Id
  @Column(length = 140)
  private String noticeId;

  @Column(nullable = false, length = 64)
  private String recallId;

  @Column(nullable = false, length = 64)
  private String orderId;

  @Column(nullable = false)
  private String customerEmail;

  /** The free return opened for the order (null if it already had another return). */
  @Column(length = 64)
  private String returnId;

  @Column(nullable = false)
  private Instant sentAt;

  protected RecallNoticeEntity() {}

  RecallNoticeEntity(String recallId, String orderId, String customerEmail, String returnId) {
    this.noticeId = id(recallId, orderId);
    this.recallId = recallId;
    this.orderId = orderId;
    this.customerEmail = customerEmail;
    this.returnId = returnId;
  }

  static String id(String recallId, String orderId) {
    return recallId + "/" + orderId;
  }

  @PrePersist
  void created() {
    sentAt = Instant.now();
  }

  public String getRecallId() { return recallId; }
  public String getOrderId() { return orderId; }
  public String getCustomerEmail() { return customerEmail; }
  public String getReturnId() { return returnId; }
  public Instant getSentAt() { return sentAt; }
}
