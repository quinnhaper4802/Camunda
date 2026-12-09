package com.example.orders.api;

import com.example.orders.process.DecisionInsights;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Decision insights: evaluations, rule hits, results and failures of the app's DMN decisions. */
@Validated
@RestController
public class DecisionController {

  private final DecisionInsights insights;

  public DecisionController(DecisionInsights insights) {
    this.insights = insights;
  }

  @GetMapping("/ops/decisions")
  public List<DecisionInsights.DecisionSummary> list() {
    return insights.list();
  }

  @GetMapping("/ops/decisions/{decisionId}")
  public DecisionInsights.Insight insight(
      @PathVariable @Pattern(regexp = "[A-Za-z0-9_.-]{1,100}", message = "a decision id") String decisionId,
      @RequestParam(defaultValue = "200") @Min(1) @Max(DecisionInsights.MAX_SAMPLE) int sample) {
    return insights.insight(decisionId, sample);
  }
}
