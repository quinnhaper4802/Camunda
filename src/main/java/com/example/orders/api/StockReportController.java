package com.example.orders.api;

import com.example.orders.stockreport.StockReportProperties;
import com.example.orders.stockreport.StockReportService;
import com.example.orders.stockreport.StockReportService.ReportView;
import com.example.orders.stockreport.StockReportTrigger;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The stock report (stock-report process).
 * <ul>
 *   <li>GET /stock-reports: the schedule and the latest 10 reports, newest first</li>
 *   <li>POST /stock-reports: run the report now (publishes "StockReportRequested"), 202</li>
 * </ul>
 */
@RestController
@RequestMapping("/stock-reports")
public class StockReportController {

  /** Body of GET /stock-reports. */
  public record StockReports(String schedule, String slowAfter, List<ReportView> reports) {}

  private final StockReportService reports;
  private final StockReportTrigger trigger;
  private final StockReportProperties properties;

  public StockReportController(StockReportService reports, StockReportTrigger trigger,
      StockReportProperties properties) {
    this.reports = reports;
    this.trigger = trigger;
    this.properties = properties;
  }

  @GetMapping
  public StockReports list() {
    return new StockReports(StockReportService.SCHEDULE, properties.slowAfter().toString(), reports.latest());
  }

  @PostMapping
  public ResponseEntity<Map<String, Object>> runNow(Principal user) {
    long messageKey = trigger.requestReport(user == null ? null : user.getName());
    return ResponseEntity.accepted().body(Map.of("messageKey", messageKey));
  }
}
