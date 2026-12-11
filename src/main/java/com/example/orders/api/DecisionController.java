package com.example.orders.api;

import com.example.orders.process.DecisionInsights;
import com.example.orders.process.DecisionTrial;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Decision insights: evaluations, rule hits, results and failures of the app's DMN decisions. */
@Validated
@RestController
public class DecisionController {

  private static final String ID = "[A-Za-z0-9_.-]{1,100}";

  /** Body of POST /ops/decisions/{id}/try; without a version the newest is evaluated. */
  public record TryRequest(@Min(1) Integer version, @Min(1) Integer compareWith,
      @NotNull @Size(max = 50) Map<String, Object> variables) {}

  private final DecisionInsights insights;
  private final DecisionTrial trial;

  public DecisionController(DecisionInsights insights, DecisionTrial trial) {
    this.insights = insights;
    this.trial = trial;
  }

  @GetMapping("/ops/decisions")
  public List<DecisionInsights.DecisionSummary> list() {
    return insights.list();
  }

  @GetMapping("/ops/decisions/{decisionId}")
  public DecisionInsights.Insight insight(
      @PathVariable @Pattern(regexp = ID, message = "a decision id") String decisionId,
      @RequestParam(defaultValue = "200") @Min(1) @Max(DecisionInsights.MAX_SAMPLE) int sample) {
    return insights.insight(decisionId, sample);
  }

  /** What to fill in to try a decision: its versions and variables, with the values of a real evaluation. */
  @GetMapping("/ops/decisions/{decisionId}/try")
  public DecisionTrial.Form form(
      @PathVariable @Pattern(regexp = ID, message = "a decision id") String decisionId,
      @RequestParam(required = false) @Pattern(regexp = "[A-Za-z0-9_-]{1,64}", message = "an order id") String orderId) {
    return trial.form(decisionId, orderId);
  }

  /** Evaluates the decision with these variables; changes nothing but Camunda's list of evaluations. */
  @PostMapping("/ops/decisions/{decisionId}/try")
  public DecisionTrial.Result run(
      @PathVariable @Pattern(regexp = ID, message = "a decision id") String decisionId,
      @Valid @RequestBody TryRequest request) {
    return trial.run(decisionId, request.version(), request.compareWith(), request.variables());
  }
}
