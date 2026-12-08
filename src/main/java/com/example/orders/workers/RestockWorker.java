package com.example.orders.workers;

import com.example.orders.inventory.InventoryService;
import com.example.orders.suppliers.QuoteService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service tasks of restock-process: order from the chosen supplier, then book the delivery.
 * (The quotes before it are in {@link QuoteWorker}.)
 */
@Component
public class RestockWorker {

  private static final Logger LOG = LoggerFactory.getLogger(RestockWorker.class);

  private final InventoryService inventory;
  private final QuoteService quotes;

  public RestockWorker(InventoryService inventory, QuoteService quotes) {
    this.inventory = inventory;
    this.quotes = quotes;
  }

  /**
   * "Create purchase order": orders from the quote that "Pick the best quote" chose. In a real app,
   * a call to that supplier's ordering system. The delivery timer uses the supplier's lead time.
   */
  @JobWorker(type = "create-purchase-order")
  public Map<String, Object> createPurchaseOrder(@Variable String sku, @Variable String rfqId,
      @Variable Integer quantity, @Variable Map<String, Object> bestQuote, @Variable Map<String, Object> choice) {
    String supplier = String.valueOf(bestQuote.get("supplier"));
    String purchaseOrderId = quotes.accept(rfqId, supplier, String.valueOf(choice.get("strategy")),
        String.valueOf(choice.get("reason")));
    LOG.info("[create-purchase-order] {} x {} ordered from {} as {} ({}, {} EUR, delivery {})", quantity, sku,
        supplier, purchaseOrderId, choice.get("strategy"), bestQuote.get("total"), bestQuote.get("leadTime"));
    return Map.of(
        "purchaseOrderId", purchaseOrderId,
        "supplierLeadTime", String.valueOf(bestQuote.get("leadTime")));
  }

  /** "Add delivered stock": idempotent per purchase order. */
  @JobWorker(type = "add-stock")
  public Map<String, Object> addStock(@Variable String sku, @Variable Integer quantity,
      @Variable String purchaseOrderId) {
    int stock = inventory.addStock(sku, quantity, purchaseOrderId);
    LOG.info("[add-stock] {} received {} units ({}), stock now {}", sku, quantity, purchaseOrderId, stock);
    return Map.of("stockAfterDelivery", stock);
  }
}
