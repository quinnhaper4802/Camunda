package com.example.orders.api;

import com.example.orders.alerts.AlertRule;
import com.example.orders.alerts.Alerts;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.security.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Alerts: what is above its limit now, what was, and the limits. */
@RestController
public class AlertController {

  public record RuleRequest(@NotNull @Min(0) @Max(1_000_000) Long limit, @NotNull Boolean enabled) {}

  private final Alerts alerts;

  public AlertController(Alerts alerts) {
    this.alerts = alerts;
  }

  @GetMapping("/ops/alerts")
  public Alerts.Overview overview() {
    return alerts.overview();
  }

  @GetMapping("/ops/alerts/unseen")
  public Map<String, Long> unseen() {
    return Map.of("count", alerts.unseen());
  }

  /** Checks every rule now instead of waiting for the next time. */
  @PostMapping("/ops/alerts/check")
  public Alerts.Overview check() {
    alerts.check();
    return alerts.overview();
  }

  @PutMapping("/ops/alerts/rules/{rule}")
  public Alerts.Overview set(@PathVariable AlertRule rule, @Valid @RequestBody RuleRequest request, Principal user) {
    return alerts.set(rule, request.limit(), request.enabled(), user.getName());
  }

  @PostMapping("/ops/alerts/{alertId}/seen")
  public Alerts.Alert seen(@PathVariable String alertId, Principal user) {
    return alerts.seen(alertId, user.getName());
  }
}
