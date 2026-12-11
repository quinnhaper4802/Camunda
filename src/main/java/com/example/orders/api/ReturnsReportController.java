package com.example.orders.api;

import com.example.orders.returns.ReturnsReport;
import com.example.orders.returns.ReturnsReport.Report;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Why the orders delivered in the last days came back, and which products. */
@Validated
@RestController
public class ReturnsReportController {

  private final ReturnsReport returns;

  public ReturnsReportController(ReturnsReport returns) {
    this.returns = returns;
  }

  @GetMapping("/reports/returns")
  public Report returns(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days,
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int limit) {
    return returns.report(days, limit);
  }
}
