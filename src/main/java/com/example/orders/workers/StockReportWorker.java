package com.example.orders.workers;

import com.example.orders.stockreport.StockReportService;
import com.example.orders.stockreport.StockReportService.Finding;
import com.example.orders.stockreport.StockReportService.Kind;
import com.example.orders.stockreport.StockReportService.ReportView;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Service tasks of the stock-report process (started by its timer or by "Run report now"). */
@Component
public class StockReportWorker {

  private static final Logger LOG = LoggerFactory.getLogger(StockReportWorker.class);

  private static final int LOGGED_LINES = 10;

  private final StockReportService reports;

  public StockReportWorker(StockReportService reports) {
    this.reports = reports;
  }

  /**
   * "Collect stock figures". An instance started by the timer has no variables at all, so
   * reportTrigger is only set when the message start event started it.
   */
  @JobWorker(type = "stock-report-collect")
  public Map<String, Object> collect(ActivatedJob job,
      @Variable(name = "reportTrigger", optional = true) String trigger,
      @Variable(name = "requestedBy", optional = true) String requestedBy) {
    ReportView report = reports.collect(trigger, requestedBy, job.getProcessInstanceKey());
    LOG.info("[stock-report-collect] {} ({}{}): {} products, {} finding(s)", report.reportId(), report.trigger(),
        requestedBy == null ? "" : " by " + requestedBy, report.products(), report.findings());
    return Map.of("report", Map.of(
        "reportId", report.reportId(),
        "trigger", report.trigger(),
        "findings", report.findings(),
        "outOfStock", count(report, Kind.OUT_OF_STOCK),
        "lowStock", count(report, Kind.LOW_NOT_REORDERED) + count(report, Kind.LOW_REORDERING),
        "slowMovers", count(report, Kind.SLOW_MOVER)));
  }

  /** "Send report to purchasing": a real system would e-mail it; the demo logs it. */
  @JobWorker(type = "stock-report-notify")
  public void notifyPurchasing(@Variable Map<String, Object> report) {
    ReportView sent = reports.markNotified(String.valueOf(report.get("reportId")));
    if (sent == null) {
      LOG.info("[stock-report-notify] {} no longer stored, nothing sent", report.get("reportId"));
      return;
    }
    LOG.info("[stock-report-notify] {} sent to purchasing ({} finding(s)):", sent.reportId(), sent.findings());
    for (Finding line : sent.lines().stream().limit(LOGGED_LINES).toList()) {
      LOG.info("[stock-report-notify]   {} {} {}", line.kind(), line.sku(), line.text());
    }
    if (sent.lines().size() > LOGGED_LINES) {
      LOG.info("[stock-report-notify]   ... and {} more", sent.lines().size() - LOGGED_LINES);
    }
  }

  private static long count(ReportView report, Kind kind) {
    return report.lines().stream().filter(l -> l.kind() == kind).count();
  }
}
