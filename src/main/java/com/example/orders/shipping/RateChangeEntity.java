package com.example.orders.shipping;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** One version of the shipping-carrier decision that this app deployed: who, why and what changed. */
@Entity
@Table(name = "rate_changes")
public class RateChangeEntity {

  /** Camunda's key of the new decision definition version. */
  @Id
  private Long decisionKey;

  @Column(nullable = false)
  private int version;

  @Column(nullable = false, length = 64)
  private String operator;

  @Column(length = 200)
  private String note;

  /** What changed, one line per rule ("Germany, small: cost 4.50 -> 5.25"). */
  @Column(nullable = false, length = 4000)
  private String summary;

  /** Set when the change brought back an earlier version. */
  private Integer restoredFrom;

  @Column(nullable = false)
  private Instant createdAt;

  protected RateChangeEntity() {}

  public RateChangeEntity(long decisionKey, int version, String operator, String note, String summary, Integer restoredFrom) {
    this.decisionKey = decisionKey;
    this.version = version;
    this.operator = operator;
    this.note = note;
    this.summary = summary;
    this.restoredFrom = restoredFrom;
    this.createdAt = Instant.now();
  }

  public Long getDecisionKey() { return decisionKey; }
  public int getVersion() { return version; }
  public String getOperator() { return operator; }
  public String getNote() { return note; }
  public String getSummary() { return summary; }
  public Integer getRestoredFrom() { return restoredFrom; }
  public Instant getCreatedAt() { return createdAt; }
}
