package com.example.orders.alerts;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** One time a value went above its limit, until it came back. */
@Entity
@Table(name = "alerts")
public class AlertEntity {

  @Id
  @Column(length = 64)
  private String alertId;

  @Column(nullable = false, length = 40)
  private String rule;

  @Column(name = "limit_value", nullable = false)
  private long limit;

  @Column(nullable = false)
  private long lastValue;

  @Column(nullable = false)
  private long peak;

  @Column(nullable = false)
  private Instant raisedAt;

  private Instant endedAt;

  /** Why it ended: the value came back, the limit was changed, or the rule was turned off. */
  @Column(length = 200)
  private String endedBecause;

  @Column(length = 64)
  private String seenBy;

  private Instant seenAt;

  protected AlertEntity() {}

  AlertEntity(String alertId, AlertRule rule, long limit, long value, Instant at) {
    this.alertId = alertId;
    this.rule = rule.name();
    this.limit = limit;
    this.lastValue = value;
    this.peak = value;
    this.raisedAt = at;
  }

  public String getAlertId() { return alertId; }
  public String getRule() { return rule; }
  public long getLimit() { return limit; }
  public long getLastValue() { return lastValue; }
  public long getPeak() { return peak; }
  public Instant getRaisedAt() { return raisedAt; }
  public Instant getEndedAt() { return endedAt; }
  public String getEndedBecause() { return endedBecause; }
  public String getSeenBy() { return seenBy; }
  public Instant getSeenAt() { return seenAt; }

  void update(long value, long limit) {
    this.lastValue = value;
    this.limit = limit;
    this.peak = Math.max(peak, value);
  }

  void end(String because, Instant at) {
    this.endedBecause = because;
    this.endedAt = at;
  }

  void seen(String by, Instant at) {
    this.seenBy = by;
    this.seenAt = at;
  }
}
