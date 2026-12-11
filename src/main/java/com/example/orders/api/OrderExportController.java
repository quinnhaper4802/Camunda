package com.example.orders.api;

import com.example.orders.order.OrderExport;
import com.example.orders.order.OrderExport.Filter;
import com.example.orders.order.OrderExport.Group;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * GET /orders/export.csv: the orders of a status group, a text and a range of days as a CSV file;
 * GET /orders/export/count: how many orders the same filter finds.
 */
@Validated
@RestController
public class OrderExportController {

  private static final String GROUPS = "all|running|completed|failed|backorder";
  private static final String GROUPS_MESSAGE = "must be all, running, completed, failed or backorder";

  private final OrderExport export;

  public OrderExportController(OrderExport export) {
    this.export = export;
  }

  @GetMapping("/orders/export/count")
  public Map<String, Long> count(
      @RequestParam(defaultValue = "all") @Pattern(regexp = GROUPS, message = GROUPS_MESSAGE) String status,
      @RequestParam(defaultValue = "") @Size(max = 100) String q,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(defaultValue = "UTC") String zone) {
    return Map.of("orders", export.count(filter(status, q, from, to, zone(zone))));
  }

  @GetMapping("/orders/export.csv")
  public void csv(
      @RequestParam(defaultValue = "all") @Pattern(regexp = GROUPS, message = GROUPS_MESSAGE) String status,
      @RequestParam(defaultValue = "") @Size(max = 100) String q,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(defaultValue = "UTC") String zone, HttpServletResponse response) throws IOException {
    ZoneId zoneId = zone(zone);
    Filter filter = filter(status, q, from, to, zoneId);
    response.setContentType("text/csv;charset=UTF-8");
    response.setHeader("Content-Disposition",
        "attachment; filename=\"orders-" + status + "-" + LocalDate.now(zoneId) + ".csv\"");
    Writer out = new OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8);
    out.write('\uFEFF'); // tells Excel the file is UTF-8
    export.write(filter, zoneId, out);
    out.flush();
  }

  /** Both days count in full, in the caller's time zone. */
  private static Filter filter(String status, String q, LocalDate from, LocalDate to, ZoneId zone) {
    if (from != null && to != null && to.isBefore(from)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "to must not be before from.");
    }
    try {
      return new Filter(Group.valueOf(status.toUpperCase(Locale.ROOT)), q,
          from == null ? Instant.EPOCH : from.atStartOfDay(zone).toInstant(),
          to == null ? Instant.now() : to.plusDays(1).atStartOfDay(zone).toInstant());
    } catch (DateTimeException | ArithmeticException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "from and to must be real days.");
    }
  }

  private static ZoneId zone(String zone) {
    try {
      return ZoneId.of(zone);
    } catch (DateTimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown time zone " + zone + ".");
    }
  }
}
