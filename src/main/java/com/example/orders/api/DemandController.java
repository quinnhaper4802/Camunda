package com.example.orders.api;

import com.example.orders.inventory.ProductDemand;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /inventory/demand: what was sold, missed and returned per product, and how long the stock lasts. */
@Validated
@RestController
public class DemandController {

  private final ProductDemand demand;

  public DemandController(ProductDemand demand) {
    this.demand = demand;
  }

  @GetMapping("/inventory/demand")
  public ProductDemand.Report report(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days,
      @RequestParam(defaultValue = "15") @Min(1) @Max(200) int limit) {
    return demand.report(days, limit);
  }
}
