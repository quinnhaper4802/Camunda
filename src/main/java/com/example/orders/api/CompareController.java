package com.example.orders.api;

import com.example.orders.process.OrderComparison;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** GET /orders/{id}/compare/{other}: two orders side by side, step by step. */
@RestController
public class CompareController {

  private final OrderComparison comparison;

  public CompareController(OrderComparison comparison) {
    this.comparison = comparison;
  }

  @GetMapping("/orders/{orderId}/compare/{otherId}")
  public OrderComparison.Comparison compare(@PathVariable String orderId, @PathVariable String otherId) {
    return comparison.compare(orderId, otherId);
  }
}
