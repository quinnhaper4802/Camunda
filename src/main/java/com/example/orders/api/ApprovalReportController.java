package com.example.orders.api;

import com.example.orders.process.ApprovalReport;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /ops/approvals: what was approved and rejected, by whom, and how long it took. */
@Validated
@RestController
public class ApprovalReportController {

  private final ApprovalReport approvals;

  public ApprovalReportController(ApprovalReport approvals) {
    this.approvals = approvals;
  }

  @GetMapping("/ops/approvals")
  public ApprovalReport.Report report(@RequestParam(defaultValue = "7") @Min(1) @Max(90) int days) {
    return approvals.report(days);
  }
}
