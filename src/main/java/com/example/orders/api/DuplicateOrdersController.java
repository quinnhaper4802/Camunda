package com.example.orders.api;

import com.example.orders.order.DuplicateOrders;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Orders that look like the same order placed twice. */
@RestController
@Validated
public class DuplicateOrdersController {

  private final DuplicateOrders duplicates;

  public DuplicateOrdersController(DuplicateOrders duplicates) {
    this.duplicates = duplicates;
  }

  @GetMapping("/orders/duplicates")
  public DuplicateOrders.Report find(@RequestParam(defaultValue = "7") @Min(1) @Max(90) int days,
      @RequestParam(defaultValue = "10") @Min(1) @Max(1440) int withinMinutes) {
    return duplicates.find(days, withinMinutes, Instant.now());
  }
}
