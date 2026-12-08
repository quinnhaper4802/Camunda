package com.example.orders.workers;

import com.example.orders.config.AppProperties;
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.PurchaseOrder;
import com.example.orders.inventory.NotReorderableException;
import com.example.orders.inventory.ProductNotFoundException;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.exception.CamundaError;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Service tasks of restock-process: order from the supplier, then book the delivery. */
@Component
public class RestockWorker {

  private static final Logger LOG = LoggerFactory.getLogger(RestockWorker.class);

  private final InventoryService inventory;
  private final AppProperties properties;

  public RestockWorker(InventoryService inventory, AppProperties properties) {
    this.inventory = inventory;
    this.properties = properties;
  }

  /** "Create purchase order": in a real app, a call to the supplier's ordering system. */
  @JobWorker(type = "create-purchase-order")
  public Map<String, Object> createPurchaseOrder(@Variable String sku) {
    try {
      PurchaseOrder po = inventory.purchaseOrderFor(sku);
      String purchaseOrderId = "PO-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
      LOG.info("[create-purchase-order] {} x {} ({}) ordered as {}", po.quantity(), sku, po.name(), purchaseOrderId);
      return Map.of(
          "purchaseOrderId", purchaseOrderId,
          "quantity", po.quantity(),
          "supplierLeadTime", properties.inventory().supplierLeadTime().toString());
    } catch (NotReorderableException | ProductNotFoundException e) {
      // Business outcome, modeled in the diagram: ends at "Not reordered"
      throw CamundaError.bpmnError("NOT_REORDERABLE", e.getMessage());
    }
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
