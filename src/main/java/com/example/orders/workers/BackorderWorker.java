package com.example.orders.workers;

import com.example.orders.config.AppProperties;
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.RestockTrigger;
import com.example.orders.order.OrderService;
import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Back-orders: an order with out-of-stock items waits for the restock instead of being cancelled.
 *
 * <ul>
 *   <li>order-process "Place back-order" (place-backorder): records what the order waits for and
 *       until when, and starts a restock for each missing SKU.</li>
 *   <li>order-process "Resume back-order" (resume-backorder): the stock arrived; forget the lines
 *       that could not be reserved so "Reserve stock" asks for them again.</li>
 *   <li>restock-process "Find orders waiting for it" (find-backorders) and "Tell waiting orders:
 *       stock arrived" (wake-backorder): after a delivery, publish the message "StockArrived" to
 *       each waiting order (correlation key = orderId). Process-to-process messaging: the restock
 *       doesn't know or care where those orders are in their process.</li>
 * </ul>
 */
@Component
public class BackorderWorker {

  private static final Logger LOG = LoggerFactory.getLogger(BackorderWorker.class);

  /** Message caught by the event-based gateway "wait for stock" in order-process. */
  public static final String STOCK_ARRIVED_MESSAGE = "StockArrived";

  private final OrderService orders;
  private final InventoryService inventory;
  private final RestockTrigger restock;
  private final CamundaClient camunda;
  private final AppProperties properties;

  public BackorderWorker(OrderService orders, InventoryService inventory, RestockTrigger restock,
      CamundaClient camunda, AppProperties properties) {
    this.orders = orders;
    this.inventory = inventory;
    this.restock = restock;
    this.camunda = camunda;
    this.properties = properties;
  }

  @JobWorker(type = "place-backorder")
  public Map<String, Object> placeBackorder(@Variable String orderId,
      @Variable Map<String, Object> stockCheck,
      @Variable(name = "backorderWaits", optional = true) Integer backorderWaits) {
    List<String> skus = missingSkus(stockCheck);
    Instant until = orders.recordBackorder(orderId, skus, properties.backorders().maxWait());
    skus.forEach(this::startRestock);
    LOG.info("[place-backorder] order={} waits for {} until {}", orderId, skus, until);
    // How often the order waited: the customer is only told the first time
    int waits = backorderWaits == null ? 1 : backorderWaits + 1;
    return Map.of("backorderUntil", until.toString(), "backorderWaits", waits);
  }

  @JobWorker(type = "resume-backorder")
  public void resumeBackorder(@Variable String orderId,
      @Variable(name = "restockedSku", optional = true) String restockedSku) {
    int lines = inventory.forgetUnavailable(orderId);
    orders.clearBackorder(orderId);
    LOG.info("[resume-backorder] order={} {} arrived: trying {} line(s) again", orderId, restockedSku, lines);
  }

  @JobWorker(type = "find-backorders")
  public Map<String, Object> findBackorders(@Variable String sku) {
    List<String> waiting = orders.waitingFor(sku);
    LOG.info("[find-backorders] {} order(s) wait for {}: {}", waiting.size(), sku, waiting);
    return Map.of("waitingOrders", waiting);
  }

  /**
   * A retried job may publish twice. That's harmless: the order then simply checks the stock
   * once more (and waits again if it still isn't enough).
   */
  @JobWorker(type = "wake-backorder")
  public void wakeBackorder(@Variable String waitingOrderId, @Variable String sku) {
    camunda.newPublishMessageCommand()
        .messageName(STOCK_ARRIVED_MESSAGE)
        .correlationKey(waitingOrderId)
        // Buffered for a while: if the order is just about to start waiting, it still gets it
        .timeToLive(Duration.ofMinutes(10))
        .variables(Map.of("restockedSku", sku))
        .send()
        .join();
    LOG.info("[wake-backorder] told order {} that {} arrived", waitingOrderId, sku);
  }

  @SuppressWarnings("unchecked")
  private static List<String> missingSkus(Map<String, Object> stockCheck) {
    Object missing = stockCheck == null ? null : stockCheck.get("missingSkus");
    return missing instanceof List<?> list
        ? ((List<Object>) list).stream().map(String::valueOf).distinct().toList()
        : List.of();
  }

  /** Orders the missing product. A failure must not fail the order: it still waits (and gives up at the deadline). */
  private void startRestock(String sku) {
    try {
      inventory.requestRestock(sku);
      // Dropped if a restock for this SKU is already running: that one wakes this order too
      restock.requestRestock(sku, "backorder");
    } catch (RuntimeException e) {
      inventory.clearRestockRequest(sku);
      LOG.warn("[place-backorder] could not request a restock for {}: {}", sku, e.getMessage());
    }
  }
}
