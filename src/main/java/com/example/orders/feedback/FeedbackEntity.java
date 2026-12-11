package com.example.orders.feedback;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** What a customer said about a delivered order; one per order (feedback-process). */
@Entity
@Table(name = "order_feedback", indexes = @Index(name = "idx_feedback_asked", columnList = "askedAt"))
public class FeedbackEntity {

  @Id
  @Column(length = 64)
  private String orderId;

  @Column(nullable = false, length = 200)
  private String customerEmail;

  @Column(length = 16)
  private String customerTier;

  /** ASKED (waits for the answer), ANSWERED or NO_ANSWER. */
  @Column(nullable = false, length = 16)
  private String status;

  @Column(nullable = false)
  private Instant askedAt;

  private Long processInstanceKey;

  private Integer rating;

  @Column(length = 1000)
  private String comment;

  private Instant answeredAt;

  /** THANK, APOLOGY or CASE (DMN feedback-followup), and what it produced. */
  @Column(length = 16)
  private String followUp;

  @Column(length = 40)
  private String promoCode;

  @Column(length = 40)
  private String caseId;

  private Instant endedAt;

  protected FeedbackEntity() {}

  FeedbackEntity(String orderId, String customerEmail, String customerTier, Long processInstanceKey) {
    this.orderId = orderId;
    this.customerEmail = customerEmail;
    this.customerTier = customerTier;
    this.processInstanceKey = processInstanceKey;
    this.status = Feedback.ASKED;
    this.askedAt = Instant.now();
  }

  void answer(int rating, String comment) {
    this.status = Feedback.ANSWERED;
    this.rating = rating;
    this.comment = comment;
    this.answeredAt = Instant.now();
  }

  void noAnswer() {
    this.status = Feedback.NO_ANSWER;
    this.endedAt = Instant.now();
  }

  void followedUp(String followUp, String promoCode, String caseId) {
    this.followUp = followUp;
    if (promoCode != null) this.promoCode = promoCode;
    if (caseId != null) this.caseId = caseId;
    this.endedAt = Instant.now();
  }

  void promoCode(String code) { this.promoCode = code; }
  void caseId(String id) { this.caseId = id; }

  public String getOrderId() { return orderId; }
  public String getCustomerEmail() { return customerEmail; }
  public String getCustomerTier() { return customerTier; }
  public String getStatus() { return status; }
  public Instant getAskedAt() { return askedAt; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public Integer getRating() { return rating; }
  public String getComment() { return comment; }
  public Instant getAnsweredAt() { return answeredAt; }
  public String getFollowUp() { return followUp; }
  public String getPromoCode() { return promoCode; }
  public String getCaseId() { return caseId; }
  public Instant getEndedAt() { return endedAt; }
}
