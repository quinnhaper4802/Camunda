package com.example.orders.notifications;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/**
 * One message to a customer, sent by a job worker. The job key is unique: a job that is delivered
 * again (its worker timed out, or completing it failed) doesn't send the message twice.
 */
@Entity
@Table(name = "notifications",
    uniqueConstraints = @UniqueConstraint(name = "uk_notifications_job", columnNames = "jobKey"),
    indexes = @Index(name = "idx_notifications_subject", columnList = "subjectType, subjectId"))
public class NotificationEntity {

  @Id
  @Column(length = 32)
  private String notificationId;

  @Column(nullable = false)
  private long jobKey;

  @Column(nullable = false, length = 16)
  private String subjectType;

  @Column(nullable = false, length = 64)
  private String subjectId;

  @Column(length = 254)
  private String recipient;

  @Column(nullable = false, length = 40)
  private String template;

  @Column(nullable = false, length = 1000)
  private String text;

  @Column(length = 32)
  private String jobType;

  private Long processInstanceKey;

  @Column(length = 100)
  private String elementId;

  @Column(nullable = false)
  private Instant sentAt;

  /** How often the same job came again and was not sent again. */
  @Column(nullable = false)
  private int duplicates;

  private Instant lastDuplicateAt;

  protected NotificationEntity() {}

  NotificationEntity(String notificationId, long jobKey, String subjectType, String subjectId, String recipient,
      String template, String text, String jobType, Long processInstanceKey, String elementId) {
    this.notificationId = notificationId;
    this.jobKey = jobKey;
    this.subjectType = subjectType;
    this.subjectId = subjectId;
    this.recipient = recipient;
    this.template = template;
    this.text = text.length() > 1000 ? text.substring(0, 997) + "..." : text;
    this.jobType = jobType;
    this.processInstanceKey = processInstanceKey;
    this.elementId = elementId;
    this.sentAt = Instant.now();
  }

  void countDuplicate() {
    duplicates++;
    lastDuplicateAt = Instant.now();
  }

  public String getNotificationId() { return notificationId; }
  public long getJobKey() { return jobKey; }
  public String getSubjectType() { return subjectType; }
  public String getSubjectId() { return subjectId; }
  public String getRecipient() { return recipient; }
  public String getTemplate() { return template; }
  public String getText() { return text; }
  public String getJobType() { return jobType; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getElementId() { return elementId; }
  public Instant getSentAt() { return sentAt; }
  public int getDuplicates() { return duplicates; }
  public Instant getLastDuplicateAt() { return lastDuplicateAt; }
}
