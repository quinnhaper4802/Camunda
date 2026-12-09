package com.example.orders.workers;

import com.example.orders.config.AppProperties;
import java.util.List;
import java.util.Map;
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
  private final AppProperties properties;

  public RegistrationWorker(OrderService orders, AppProperties properties) {
    this.orders = orders;
    this.properties = properties;
  }

  /**
   * Also returns the approval timings as process variables (ISO 8601 durations) and the approval
   * rounds ([1], or [1, 2] for the four-eyes rule), so "Approve order" reads them whichever way
   * the order came in.
   */
  @JobWorker(type = "register-order")
  public Map<String, Object> register(ActivatedJob job, @VariablesAsType OrderVariables order) {
    String source = order.orderSource() == null ? "unknown" : order.orderSource();
    orders.register(order.orderId(), job.getProcessInstanceKey(), source,
        order.customerEmail(), order.customerTier() == null ? "STANDARD" : order.customerTier(),
        order.amount());
    orders.recordShippingAddress(order.orderId(), order.shippingAddress());
    LOG.info("[register-order] order={} source={} instance={}",
        order.orderId(), source, job.getProcessInstanceKey());
    return Map.of(
        "approvalRemindEvery", properties.approval().remindEvery().toString(),
        "approvalEscalateAfter", properties.approval().escalateAfter().toString(),
        "approvalRounds", approvalRounds(order.amount()));
  }

  /** One approval round, or two (four-eyes rule) from app.approval.four-eyes-from. */
  List<Integer> approvalRounds(Double amount) {
    boolean fourEyes = amount != null
        && java.math.BigDecimal.valueOf(amount).compareTo(properties.approval().fourEyesFrom()) >= 0;
    return fourEyes ? List.of(1, 2) : List.of(1);
  }
}
