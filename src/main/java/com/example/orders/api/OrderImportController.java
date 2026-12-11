package com.example.orders.api;

import com.example.orders.orderimport.OrderImport;
import com.example.orders.orderimport.OrderImport.Report;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Orders from a CSV file, sent as the request body (text/csv). */
@RestController
public class OrderImportController {

  static final int MAX_BYTES = 500_000;

  private final OrderImport orderImport;

  public OrderImportController(OrderImport orderImport) {
    this.orderImport = orderImport;
  }

  /** What an import would do, row by row. Places nothing. */
  @PostMapping(path = "/orders/import/check", consumes = "text/csv")
  public Report check(HttpServletRequest request) throws IOException {
    return orderImport.check(body(request));
  }

  /** 422 with the same report if a row is wrong; then no order is placed. */
  @PostMapping(path = "/orders/import", consumes = "text/csv")
  public ResponseEntity<Report> place(HttpServletRequest request) throws IOException {
    Report report = orderImport.place(body(request));
    HttpStatus status = report.invalid() > 0 ? HttpStatus.UNPROCESSABLE_ENTITY
        : report.failed() > 0 ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.OK;
    return ResponseEntity.status(status).body(report);
  }

  private static byte[] body(HttpServletRequest request) throws IOException {
    byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
    if (body.length > MAX_BYTES) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "The file is larger than " + MAX_BYTES / 1000 + " kB.");
    }
    return body;
  }
}
