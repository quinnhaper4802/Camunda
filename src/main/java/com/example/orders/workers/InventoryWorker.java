package com.example.orders.workers;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ReservationResult;
import com.example.orders.inventory.RestockTrigger;
import com.example.orders.model.OrderItem;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.annotation.VariablesAsType;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stock for orders, against the inventory database.
 *
 * <ul>
 *   <li>"Reserve stock (per item)" (reserve-stock): multi-instance, one job per order line, run in
 *       parallel. Each job sees its line as the local variable "item" and its position as
 *       "loopCounter", and returns a local "reservation"; the multi-instance collects them into
 *       "reservations".</li>
 *   <li>"Release reserved stock" (release-stock): the compensation handler of the reservation.
 *       Camunda runs it when the order fails or is cancelled after stock was reserved.</li>
 * </ul>
 */
@Component
public class InventoryWorker {

  private static final Logger LOG = LoggerFactory.getLogger(InventoryWorker.class);

  private final InventoryService inventory;
  private final RestockTrigger restock;

  public InventoryWorker(InventoryService inventory, RestockTrigger restock) {
    this.inventory = inventory;
    this.restock = restock;
  }

  /** Only the variables this job needs. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record ReserveStockVariables(String orderId, OrderItem item, Integer loopCounter) {}

  @JobWorker(type = "reserve-stock")
  public Map<String, Object> reserveStock(@VariablesAsType ReserveStockVariables vars) {
    OrderItem item = vars.item();
    int lineNo = vars.loopCounter() == null ? 1 : vars.loopCounter();

    ReservationResult result = inventory.reserve(vars.orderId(), lineNo, item.sku(), item.quantity());
    LOG.info("[reserve-stock] order={} line={} sku={} qty={} reserved={} {}", vars.orderId(), lineNo,
        item.sku(), item.quantity(), result.reserved(), result.reason() == null ? "" : result.reason());

    if (result.restockNeeded()) {
      startRestock(item.sku());
    }

    Map<String, Object> reservation = new HashMap<>();
    reservation.put("sku", item.sku());
    reservation.put("quantity", item.quantity());
    reservation.put("reserved", result.reserved());
    reservation.put("reason", result.reason());
    reservation.put("backorderable", result.backorderable());
    return Map.of("reservation", reservation);
  }

  @JobWorker(type = "release-stock")
  public void releaseStock(@Variable String orderId) {
    int released = inventory.release(orderId);
    LOG.info("[release-stock] order={} released {} line(s)", orderId, released);
  }

  /** A failed restock trigger must not fail the customer's order: log it and allow a retry later. */
  private void startRestock(String sku) {
    try {
      long messageKey = restock.requestRestock(sku, "auto");
      LOG.info("[reserve-stock] {} reached its reorder level: restock requested (message {})", sku, messageKey);
    } catch (RuntimeException e) {
      inventory.clearRestockRequest(sku);
      LOG.warn("[reserve-stock] could not request a restock for {}: {}", sku, e.getMessage());
    }
  }
}
