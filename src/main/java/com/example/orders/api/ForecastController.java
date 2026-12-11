package com.example.orders.api;

import com.example.orders.process.DeliveryForecast;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** GET /orders/{id}/forecast: when a running order will probably be delivered. */
@RestController
public class ForecastController {

  private final DeliveryForecast forecast;

  public ForecastController(DeliveryForecast forecast) {
    this.forecast = forecast;
  }

  @GetMapping("/orders/{orderId}/forecast")
  public DeliveryForecast.Forecast forecast(@PathVariable String orderId) {
    return forecast.of(orderId);
  }
}
