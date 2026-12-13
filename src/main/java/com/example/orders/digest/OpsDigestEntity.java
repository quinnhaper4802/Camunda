package com.example.orders.digest;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** One daily ops digest (ops-digest process): the figures of a period and what needs attention. */
@Entity
@Table(name = "ops_digests")
public class OpsDigestEntity {

  @Id
  @Column(length = 20)
  private String digestId;

  @Column(unique = true)
  private Long processInstanceKey;

  @Column(nullable = false, length = 20)
  private String trigger;

  @Column(length = 64)
  private String requestedBy;

  @Column(nullable = false)
  private Instant periodFrom;

  @Column(nullable = false)
  private Instant periodTo;

  /** The figures as JSON. */
  @Column(nullable = false, length = 4000)
  private String figures;

  /** What needs attention, one line each; empty when all is quiet. */
  @Column(nullable = false, length = 2000)
  private String attention;

  @Column(length = 200)
  private String sentTo;

  private Instant sentAt;

  protected OpsDigestEntity() {}

  OpsDigestEntity(String digestId, Long processInstanceKey, String trigger, String requestedBy, Instant periodFrom,
      Instant periodTo, String figures, String attention) {
    this.digestId = digestId;
    this.processInstanceKey = processInstanceKey;
    this.trigger = trigger;
    this.requestedBy = requestedBy;
    this.periodFrom = periodFrom;
    this.periodTo = periodTo;
    this.figures = figures;
    this.attention = attention;
  }

  void sent(String to, Instant at) {
    this.sentTo = to;
    this.sentAt = at;
  }

  public String getDigestId() { return digestId; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getTrigger() { return trigger; }
  public String getRequestedBy() { return requestedBy; }
  public Instant getPeriodFrom() { return periodFrom; }
  public Instant getPeriodTo() { return periodTo; }
  public String getFigures() { return figures; }
  public String getAttention() { return attention; }
  public String getSentTo() { return sentTo; }
  public Instant getSentAt() { return sentAt; }
}
