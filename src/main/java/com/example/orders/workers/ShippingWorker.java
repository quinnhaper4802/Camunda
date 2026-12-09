package com.example.orders.workers;

import com.example.orders.inventory.InventoryService;
import com.example.orders.model.OrderVariables;
import com.example.orders.order.OrderService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service task "Ship order" in shipping-process (job type: ship-order).
 *
 * <p>Pattern shown: manual job handling (autoComplete = false). The worker gets the raw
 * ActivatedJob plus a JobClient and decides itself whether to complete or fail the job,
 * including the retry count and a backoff before the next attempt.
 *
 * <p>Try it: start an order with "simulateShippingOutage": true. The job fails 3 times,
 * 5 seconds apart, then an incident appears in Operate. You can fix it there (edit the
 * variable to false, then "Retry").
 */
@Component
public class ShippingWorker {

  private static final Logger LOG = LoggerFactory.getLogger(ShippingWorker.class);

  private final OrderService orders;
  private final InventoryService inventory;

  public ShippingWorker(OrderService orders, InventoryService inventory) {
    this.orders = orders;
    this.inventory = inventory;
  }

  @JobWorker(type = "ship-order", autoComplete = false)
  public void shipOrder(JobClient client, ActivatedJob job) {
    OrderVariables order = job.getVariablesAsType(OrderVariables.class);

    if (Boolean.TRUE.equals(order.simulateShippingOutage())) {
      int retriesLeft = job.getRetries() - 1;
      LOG.warn("[ship-order] order={} shipping provider down, retries left={}",
          order.orderId(), retriesLeft);

      client.newFailCommand(job.getKey())
          .retries(retriesLeft)
          .retryBackoff(Duration.ofSeconds(5))
          .errorMessage("Shipping provider unavailable")
          .send()
          .join();
      return;
    }

    // Idempotent: a retried job reuses the tracking number of the first attempt
    String trackingNumber = order.trackingNumber() != null
        ? order.trackingNumber()
        : "TRK-" + ThreadLocalRandom.current().nextInt(100_000, 999_999);
    recordCarrier(order.orderId(), job.getVariablesAsMap().get("shipping"));
    orders.recordShipment(order.orderId(), trackingNumber);
    inventory.commit(order.orderId()); // the goods left the warehouse: no longer releasable
    LOG.info("[ship-order] order={} shipped, tracking={}", order.orderId(), trackingNumber);

    client.newCompleteCommand(job.getKey())
        .variables(Map.of("trackingNumber", trackingNumber))
        .send()
        .join();
  }

  /** The result of the "Choose carrier" business rule task: {carrier, service, cost, days}. */
  private void recordCarrier(String orderId, Object shipping) {
    if (shipping instanceof Map<?, ?> choice && choice.get("carrier") != null) {
      Object cost = choice.get("cost");
      Object days = choice.get("days");
      orders.recordCarrier(orderId, String.valueOf(choice.get("carrier")),
          choice.get("service") == null ? null : String.valueOf(choice.get("service")),
          cost instanceof Number n ? new java.math.BigDecimal(n.toString()).setScale(2, java.math.RoundingMode.HALF_UP) : null,
          days instanceof Number d ? d.intValue() : null);
    }
  }
}
