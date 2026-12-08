package com.example.orders.workers;

import com.example.orders.config.AppProperties;
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.PurchaseOrder;
import com.example.orders.inventory.NotReorderableException;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.suppliers.QuoteService;
import com.example.orders.suppliers.Supplier;
import com.example.orders.suppliers.SupplierSimulator;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.exception.CamundaError;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Supplier quotes in restock-process.
 *
 * <ul>
 *   <li>"Plan restock" (plan-restock): what to order, which suppliers to ask, how many quotes are
 *       enough, the deadline, and how many orders wait for the product (for the DMN).</li>
 *   <li>"Request quote" (request-quote): runs once per supplier, in parallel (multi-instance
 *       subprocess). The answer comes back later as the message "QuoteReceived".</li>
 *   <li>"Collect quotes" (collect-quotes): closes the request and hands the quotes to the DMN and
 *       the FEEL script that pick one.</li>
 *   <li>"Give up for now" (no-quote): nobody answered in time.</li>
 * </ul>
 */
@Component
public class QuoteWorker {

  private static final Logger LOG = LoggerFactory.getLogger(QuoteWorker.class);

  private final InventoryService inventory;
  private final OrderService orders;
  private final QuoteService quotes;
  private final SupplierSimulator simulator;
  private final AppProperties properties;

  public QuoteWorker(InventoryService inventory, OrderService orders, QuoteService quotes,
      SupplierSimulator simulator, AppProperties properties) {
    this.inventory = inventory;
    this.orders = orders;
    this.quotes = quotes;
    this.simulator = simulator;
    this.properties = properties;
  }

  @JobWorker(type = "plan-restock")
  public Map<String, Object> planRestock(ActivatedJob job, @Variable String sku) {
    PurchaseOrder po;
    try {
      po = inventory.purchaseOrderFor(sku);
    } catch (NotReorderableException | ProductNotFoundException e) {
      // Business outcome, modeled in the diagram: ends at "Not reordered"
      throw CamundaError.bpmnError("NOT_REORDERABLE", e.getMessage());
    }
    // One RFQ per restock instance: a retried job gets the same id
    String rfqId = "RFQ-" + Long.toString(job.getProcessInstanceKey(), 36).toUpperCase();
    List<String> suppliers = Supplier.ids();
    int needed = Math.min(properties.quotes().enough(), suppliers.size());
    quotes.open(rfqId, sku, po.quantity(), needed);
    int waiting = orders.waitingFor(sku).size();
    LOG.info("[plan-restock] {} x {}: asking {} for quotes ({}, {} enough, deadline {}, {} order(s) waiting)",
        po.quantity(), sku, suppliers, rfqId, needed, properties.quotes().deadline(), waiting);

    Map<String, Object> result = new HashMap<>();
    result.put("rfqId", rfqId);
    result.put("quantity", po.quantity());
    result.put("suppliers", suppliers);
    result.put("quotesNeeded", needed);
    result.put("quoteDeadline", properties.quotes().deadline().toString());
    result.put("ordersWaiting", waiting);
    return result;
  }

  @JobWorker(type = "request-quote")
  public void requestQuote(@Variable String rfqId, @Variable String supplier, @Variable String sku) {
    if (quotes.request(rfqId, supplier)) {
      // In a real app: send the request to the supplier (email, EDI, their API)
      simulator.answerLater(rfqId, supplier, sku);
      LOG.info("[request-quote] asked {} for a quote ({})", supplier, rfqId);
    }
  }

  @JobWorker(type = "collect-quotes")
  public Map<String, Object> collectQuotes(@Variable String rfqId) {
    List<Map<String, Object>> list = quotes.collect(rfqId).stream().map(QuoteService.Quote::toVariables).toList();
    return Map.of("quotes", list);
  }

  @JobWorker(type = "no-quote")
  public void noQuote(@Variable String rfqId, @Variable String sku) {
    quotes.noQuote(rfqId);
    inventory.clearRestockRequest(sku); // the next order that hits the reorder level tries again
    LOG.warn("[no-quote] no supplier answered {} in time: {} not reordered for now", rfqId, sku);
  }
}
