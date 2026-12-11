package com.example.orders.alerts;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Watches a few values and keeps an alert for as long as one is above its limit, so nobody has to look at
 * the Ops tab to notice. One alert per rule at a time; a value that can't be read changes nothing.
 */
@Service
public class Alerts {

  private static final Logger LOG = LoggerFactory.getLogger(Alerts.class);
  static final int HISTORY = 20;

  /** {@code value}: null before the first check, or when it couldn't be read ({@code problem} says why). */
  public record Rule(AlertRule rule, String label, String unit, long limit, long defaultLimit, boolean enabled, Long value,
      Instant checkedAt, String problem, String changedBy, Instant changedAt) {}

  public record Alert(String alertId, String rule, String label, String unit, long limit, long value, long peak, Instant raisedAt,
      Instant endedAt, String endedBecause, String seenBy, Instant seenAt) {}

  public record Overview(Instant at, List<Alert> active, List<Alert> ended, List<Rule> rules) {}

  private record Reading(Long value, Instant at, String problem) {}

  private final AlertValues values;
  private final AlertRuleRepository rules;
  private final AlertRepository alerts;
  private final TransactionTemplate tx;
  private final Map<AlertRule, Reading> readings = java.util.Collections.synchronizedMap(new EnumMap<>(AlertRule.class));

  public Alerts(AlertValues values, AlertRuleRepository rules, AlertRepository alerts, PlatformTransactionManager txManager) {
    this.values = values;
    this.rules = rules;
    this.alerts = alerts;
    this.tx = new TransactionTemplate(txManager);
  }

  @Scheduled(initialDelayString = "${app.alerts.first-after:20s}", fixedDelayString = "${app.alerts.every:30s}")
  public void check() {
    for (AlertRule rule : AlertRule.values()) {
      try {
        check(rule, "The value came back to the limit or below");
      } catch (RuntimeException e) {
        LOG.warn("[alerts] could not check {}: {}", rule, e.getMessage());
      }
    }
  }

  /** One check at a time, so two of them can't raise the same alert twice. */
  private synchronized void check(AlertRule rule, String ifEnded) {
    AlertRuleEntity set = rules.findById(rule.name()).orElse(null);
    if (set != null && !set.isEnabled()) {
      readings.remove(rule);
      tx.executeWithoutResult(t -> open(rule).ifPresent(a -> a.end("The rule was turned off", Instant.now())));
      return;
    }
    long value;
    try {
      value = values.value(rule); // outside the transaction: it can take seconds
      readings.put(rule, new Reading(value, Instant.now(), null));
    } catch (RuntimeException e) {
      readings.put(rule, new Reading(null, Instant.now(), e.getMessage()));
      return;
    }
    long limit = set == null ? rule.defaultLimit() : set.getLimit();
    tx.executeWithoutResult(t -> {
      AlertEntity open = open(rule).orElse(null);
      if (value > limit && open == null) {
        alerts.save(new AlertEntity("ALERT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), rule, limit, value, Instant.now()));
        LOG.warn("[alerts] {}: {} is above the limit of {}", rule.label(), value, limit);
      } else if (value > limit) {
        open.update(value, limit);
      } else if (open != null) {
        open.update(value, limit);
        open.end(ifEnded, Instant.now());
        LOG.info("[alerts] {}: {} is back within the limit of {}", rule.label(), value, limit);
      }
    });
  }

  private java.util.Optional<AlertEntity> open(AlertRule rule) {
    return alerts.findFirstByRuleAndEndedAtIsNullOrderByRaisedAtDesc(rule.name());
  }

  public Overview overview() {
    Map<String, AlertRuleEntity> set = new java.util.HashMap<>();
    rules.findAll().forEach(r -> set.put(r.getRule(), r));
    List<Rule> all = new ArrayList<>();
    for (AlertRule rule : AlertRule.values()) {
      AlertRuleEntity r = set.get(rule.name());
      Reading reading = readings.get(rule);
      all.add(new Rule(rule, rule.label(), rule.unit(), r == null ? rule.defaultLimit() : r.getLimit(), rule.defaultLimit(),
          r == null || r.isEnabled(), reading == null ? null : reading.value(), reading == null ? null : reading.at(),
          reading == null ? null : reading.problem(), r == null ? null : r.getChangedBy(), r == null ? null : r.getChangedAt()));
    }
    return new Overview(Instant.now(), alerts.findByEndedAtIsNullOrderByRaisedAtDesc().stream().map(Alerts::view).toList(),
        alerts.findByEndedAtIsNotNullOrderByEndedAtDesc(PageRequest.of(0, HISTORY)).stream().map(Alerts::view).toList(), all);
  }

  /** Alerts nobody has marked as seen yet. */
  public long unseen() {
    return alerts.countByEndedAtIsNullAndSeenAtIsNull();
  }

  /** Sets a rule's limit, or turns it on or off, and checks it right away. */
  public Overview set(AlertRule rule, long limit, boolean enabled, String by) {
    rules.save(new AlertRuleEntity(rule, limit, enabled, by));
    check(rule, "The limit was changed");
    return overview();
  }

  /** "I know": the alert stays until the value comes back, but isn't counted as new any more. */
  public Alert seen(String alertId, String by) {
    return tx.execute(t -> {
      AlertEntity alert = alerts.findById(alertId)
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no alert " + alertId + "."));
      if (alert.getSeenAt() == null) {
        alert.seen(by, Instant.now());
      }
      return view(alert);
    });
  }

  private static Alert view(AlertEntity a) {
    // A rule that an older or newer version of the app knows
    AlertRule rule = Arrays.stream(AlertRule.values()).filter(r -> r.name().equals(a.getRule())).findFirst().orElse(null);
    return new Alert(a.getAlertId(), a.getRule(), rule == null ? a.getRule() : rule.label(), rule == null ? "" : rule.unit(), a.getLimit(),
        a.getLastValue(), a.getPeak(), a.getRaisedAt(), a.getEndedAt(), a.getEndedBecause(), a.getSeenBy(), a.getSeenAt());
  }
}
