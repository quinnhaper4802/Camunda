package com.example.orders.api;

import com.example.orders.receipt.Receipts;
import com.example.orders.receipt.Receipts.Receipt;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.ZoneId;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The receipt of a paid order: as data, and as a page to print. */
@RestController
public class ReceiptController {

  private final Receipts receipts;

  public ReceiptController(Receipts receipts) {
    this.receipts = receipts;
  }

  @GetMapping("/orders/{orderId}/receipt")
  public Receipt receipt(@PathVariable String orderId) {
    return receipts.of(orderId);
  }

  /** zone: the time zone of the times on the page. */
  @GetMapping("/orders/{orderId}/receipt.html")
  public ResponseEntity<byte[]> page(@PathVariable String orderId, @RequestParam(defaultValue = "UTC") String zone) {
    ZoneId of;
    try {
      of = ZoneId.of(zone);
    } catch (DateTimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown time zone " + zone + ".");
    }
    return ResponseEntity.ok().contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
        .body(Receipts.html(receipts.of(orderId), of).getBytes(StandardCharsets.UTF_8));
  }
}
