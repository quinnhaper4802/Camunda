package com.example.orders.workers;

import com.example.orders.order.OrderService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.exception.CamundaError;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service task "Charge card" (charge-card) and its compensation handler "Refund payment"
 * (refund-payment).
 *
 * <p>Patterns shown:
 * <ul>
 *   <li>Idempotency: a job can run twice (e.g. the worker crashed after charging but before
 *       completing the job). The orderId acts as the idempotency key, so the customer is never
 *       charged twice.</li>
 *   <li>A business error is a BPMN error, caught by the "Card declined" boundary event.</li>
 *   <li>Compensation: when the customer cancels after paying, the "Undo completed work" event
 *       makes Camunda run "Refund payment" for the completed "Charge card" task.</li>
 * </ul>
 */
@Component
public class PaymentWorker {

  private static final Logger LOG = LoggerFactory.getLogger(PaymentWorker.class);

  private final OrderService orders;

  public PaymentWorker(OrderService orders) {
    this.orders = orders;
  }

  @JobWorker(type = "charge-card")
  public Map<String, Object> chargeCard(
      @Variable("orderId") String orderId,
      @Variable("amount") Double amount,
      @Variable(name = "total", optional = true) Double total,
      @Variable(name = "cardAmount", optional = true) Double cardAmount,
      @Variable("paymentMethod") String paymentMethod) {

    Optional<String> earlier = orders.existingTransaction(orderId);
    if (earlier.isPresent()) {
      LOG.info("[charge-card] order={} already charged (tx={}), not charging again", orderId, earlier.get());
      return Map.of("transactionId", earlier.get());
    }

    if ("DECLINED-CARD".equalsIgnoreCase(paymentMethod)) {
      LOG.warn("[charge-card] order={} card declined", orderId);
      throw CamundaError.bpmnError(
          "CARD_DECLINED",
          "Card was declined for order " + orderId,
          Map.of("declineReason", "INSUFFICIENT_FUNDS"));
    }

    // In a real app: call the payment provider with orderId as its idempotency key
    String transactionId = "TX-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    orders.recordPayment(orderId, transactionId);
    // "cardAmount" is what's left after the gift card; older instances only have "total" or "amount"
    LOG.info("[charge-card] order={} charged {} EUR, tx={}", orderId, toCharge(cardAmount, total, amount), transactionId);

    return Map.of("transactionId", transactionId);
  }

  @JobWorker(type = "refund-payment")
  public Map<String, Object> refundPayment(
      @Variable("orderId") String orderId,
      @Variable("transactionId") String transactionId,
      @Variable("amount") Double amount,
      @Variable(name = "total", optional = true) Double total,
      @Variable(name = "cardAmount", optional = true) Double cardAmount) {

    Optional<String> earlier = orders.existingRefund(orderId);
    if (earlier.isPresent()) {
      LOG.info("[refund-payment] order={} already refunded (refund={})", orderId, earlier.get());
      return Map.of("refundId", earlier.get());
    }

    // In a real app: call the payment provider's refund API (idempotent per transactionId)
    String refundId = "RF-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    orders.recordRefund(orderId, refundId);
    LOG.info("[refund-payment] order={} refunded {} EUR of tx={}, refund={}",
        orderId, toCharge(cardAmount, total, amount), transactionId, refundId);

    return Map.of("refundId", refundId);
  }

  private static Double toCharge(Double cardAmount, Double total, Double amount) {
    return cardAmount != null ? cardAmount : total != null ? total : amount;
  }
}
