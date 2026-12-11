package com.example.orders.api;

import com.example.orders.order.OrderAgain;
import com.example.orders.order.OrderAgain.Draft;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** A new order filled in from an old one. Places nothing. */
@RestController
public class OrderAgainController {

  private final OrderAgain again;

  public OrderAgainController(OrderAgain again) {
    this.again = again;
  }

  @GetMapping("/orders/{orderId}/again")
  public Draft again(@PathVariable String orderId) {
    return again.of(orderId);
  }
}
