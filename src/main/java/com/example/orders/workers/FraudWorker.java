package com.example.orders.workers;

import com.example.orders.fraud.FraudService;
import com.example.orders.order.FraudCheck;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The checks inside the "Fraud checks" sub-process of order-process. Which of them run is
 * decided by the inclusive gateway, not here: each worker just does its check and returns the
 * result as its own variable (emailCheck, velocityCheck, giftCardCheck).
 */
@Component
public class FraudWorker {

  private static final Logger LOG = LoggerFactory.getLogger(FraudWorker.class);

  private final FraudService fraud;

  public FraudWorker(FraudService fraud) {
    this.fraud = fraud;
  }

  @JobWorker(type = "fraud-check-email")
  public Map<String, Object> checkEmail(@Variable String orderId, @Variable String customerEmail) {
    return result("emailCheck", orderId, fraud.checkEmail(orderId, customerEmail));
  }

  @JobWorker(type = "fraud-check-velocity")
  public Map<String, Object> checkVelocity(@Variable String orderId, @Variable String customerEmail) {
    return result("velocityCheck", orderId, fraud.checkVelocity(orderId, customerEmail));
  }

  @JobWorker(type = "fraud-check-giftcard")
  public Map<String, Object> checkGiftCard(@Variable String orderId, @Variable String customerEmail,
      @Variable String giftCardCode) {
    return result("giftCardCheck", orderId, fraud.checkGiftCard(orderId, customerEmail, giftCardCode));
  }

  private static Map<String, Object> result(String variable, String orderId, FraudCheck check) {
    LOG.info("[fraud-check] order={} {}: {}{}", orderId, check.check(), check.reason(),
        check.blocked() ? " (BLOCKED)" : check.flagged() ? " (red flag)" : "");
    return Map.of(variable, check.toVariable());
  }
}
