package com.example.orders.inventory;

import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Starts restock-process for a product by publishing the "LowStock" message with the SKU as
 * correlation key. Camunda starts at most one active instance per SKU, so publishing twice
 * while a restock is running doesn't order twice.
 */
@Component
public class RestockTrigger {

  public static final String LOW_STOCK_MESSAGE = "LowStock";

  private final CamundaClient camunda;

  public RestockTrigger(CamundaClient camunda) {
    this.camunda = camunda;
  }

  /** @param reason "auto" (stock reached the reorder level) or "manual" (dashboard / API) */
  public long requestRestock(String sku, String reason) {
    return camunda.newPublishMessageCommand()
        .messageName(LOW_STOCK_MESSAGE)
        .correlationKey(sku)
        // Not buffered: if a restock for this SKU is already running, the message is dropped
        // instead of starting a second restock after the first one ends.
        .timeToLive(Duration.ZERO)
        .variables(Map.of("sku", sku, "restockReason", reason))
        .send()
        .join()
        .getMessageKey();
  }
}
