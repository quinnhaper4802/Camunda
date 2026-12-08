package com.example.orders.workers;

import com.example.orders.model.OrderItem;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.VariablesAsType;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Multi-instance service task "Reserve stock (per item)" (job type: reserve-stock).
 *
 * <p>Camunda creates one job per entry of the "items" list and runs them in parallel. Each job
 * sees its own entry as the local variable "item" and returns a local "reservation". The
 * multi-instance collects all reservations into the "reservations" list.
 */
@Component
public class InventoryWorker {

  private static final Logger LOG = LoggerFactory.getLogger(InventoryWorker.class);

  /** Only the variables this job needs. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record ReserveStockVariables(String orderId, OrderItem item) {}

  @JobWorker(type = "reserve-stock")
  public Map<String, Object> reserveStock(@VariablesAsType ReserveStockVariables vars) {
    OrderItem item = vars.item();

    // Simulation: any SKU starting with "OOS-" is out of stock.
    // In a real app: call the warehouse system with an idempotency key (orderId + sku).
    boolean reserved = item.sku() != null && !item.sku().startsWith("OOS-");
    LOG.info("[reserve-stock] order={} sku={} qty={} reserved={}",
        vars.orderId(), item.sku(), item.quantity(), reserved);

    return Map.of("reservation", Map.of(
        "sku", item.sku(),
        "quantity", item.quantity(),
        "reserved", reserved));
  }
}
