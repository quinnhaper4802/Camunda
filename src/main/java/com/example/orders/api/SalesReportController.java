package com.example.orders.api;

import com.example.orders.order.SalesReport;
import com.example.orders.order.SalesReport.Report;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.DateTimeException;
import java.time.ZoneId;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Orders and revenue of the last days, compared with the days before. */
@Validated
@RestController
public class SalesReportController {

  private final SalesReport sales;

  public SalesReportController(SalesReport sales) {
    this.sales = sales;
  }

  /** zone: where a day begins and ends. */
  @GetMapping("/reports/sales")
  public Report sales(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days,
      @RequestParam(defaultValue = "UTC") String zone) {
    ZoneId of;
    try {
      of = ZoneId.of(zone);
    } catch (DateTimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown time zone " + zone + ".");
    }
    return sales.report(days, of);
  }
}
