package com.example.orders.alerts;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** The limit somebody set for a rule. A rule without a row has its default limit and is on. */
@Entity
@Table(name = "alert_rules")
public class AlertRuleEntity {

  /** The rule's name as text: an enum column would refuse rules that are added later. */
  @Id
  @Column(length = 40)
  private String rule;

  @Column(name = "limit_value", nullable = false)
  private long limit;

  @Column(nullable = false)
  private boolean enabled;

  @Column(nullable = false, length = 64)
  private String changedBy;

  @Column(nullable = false)
  private Instant changedAt;

  protected AlertRuleEntity() {}

  AlertRuleEntity(AlertRule rule, long limit, boolean enabled, String changedBy) {
    this.rule = rule.name();
    this.limit = limit;
    this.enabled = enabled;
    this.changedBy = changedBy;
    this.changedAt = Instant.now();
  }

  public String getRule() { return rule; }
  public long getLimit() { return limit; }
  public boolean isEnabled() { return enabled; }
  public String getChangedBy() { return changedBy; }
  public Instant getChangedAt() { return changedAt; }
}
