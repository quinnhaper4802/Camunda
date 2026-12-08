package com.example.orders.workers;

import com.example.orders.model.OrderVariables;
import com.example.orders.order.OrderService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.VariablesAsType;
import io.camunda.client.api.response.ActivatedJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service task "Register order" (job type: register-order).
 *
 * <p>Orders can start from this app's REST API or from the webhook connector (without any Java
 * code involved). Registering them as the first process step means every order lands in the
 * database, whichever way it came in. The upsert is idempotent, so a retried job is harmless.
 */
@Component
public class RegistrationWorker {

  private static final Logger LOG = LoggerFactory.getLogger(RegistrationWorker.class);

  private final OrderService orders;

  public RegistrationWorker(OrderService orders) {
    this.orders = orders;
  }

  @JobWorker(type = "register-order")
  public void register(ActivatedJob job, @VariablesAsType OrderVariables order) {
    String source = order.orderSource() == null ? "unknown" : order.orderSource();
    orders.register(order.orderId(), job.getProcessInstanceKey(), source,
        order.customerEmail(), order.customerTier() == null ? "STANDARD" : order.customerTier(),
        order.amount());
    LOG.info("[register-order] order={} source={} instance={}",
        order.orderId(), source, job.getProcessInstanceKey());
  }
}
