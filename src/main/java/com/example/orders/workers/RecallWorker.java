package com.example.orders.workers;

import com.example.orders.process.ReturnProcessService;
import com.example.orders.recall.RecallService;
import com.example.orders.recall.RecallService.Notice;
import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Service tasks of recall-process. Each one is idempotent per recall (or per recall and order). */
@Component
public class RecallWorker {

  private static final Logger LOG = LoggerFactory.getLogger(RecallWorker.class);

  private final RecallService recalls;
  private final ReturnService returns;
  private final ReturnProcessService returnProcess;
  private final OrderService orders;

  public RecallWorker(RecallService recalls, ReturnService returns, ReturnProcessService returnProcess,
      OrderService orders) {
    this.recalls = recalls;
    this.returns = returns;
    this.returnProcess = returnProcess;
    this.orders = orders;
  }

  @JobWorker(type = "recall-quarantine-stock")
  public Map<String, Object> quarantineStock(@Variable String recallId) {
    return Map.of("quarantinedUnits", recalls.quarantine(recallId));
  }

  @JobWorker(type = "recall-find-delivered-orders")
  public Map<String, Object> findDeliveredOrders(@Variable String recallId) {
    List<String> delivered = recalls.deliveredOrders(recallId);
    return Map.of("deliveredOrders", delivered);
  }

  /**
   * One job per delivered order (multi-instance; "orderId" is the input element). Opens the free
   * return and starts its return-process, unless a retried job already did.
   */
  @JobWorker(type = "recall-notify-customer")
  public void notifyCustomer(@Variable String recallId, @Variable String orderId) {
    Notice notice = recalls.notifyCustomer(recallId, orderId);
    ReturnEntity freeReturn = notice.freeReturn();
    if (freeReturn != null && freeReturn.getProcessInstanceKey() == null) {
      long key = returnProcess.start(freeReturn, orders.get(orderId));
      returns.attachProcess(freeReturn.getReturnId(), key);
      LOG.info("[recall-notify-customer] order={} free return {} started (instance {})",
          orderId, freeReturn.getReturnId(), key);
    }
  }

  @JobWorker(type = "recall-close")
  public void close(@Variable String recallId) {
    recalls.close(recallId);
  }
}
