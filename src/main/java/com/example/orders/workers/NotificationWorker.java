package com.example.orders.workers;

import com.example.orders.model.OrderVariables;
import com.example.orders.order.OrderService;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.annotation.VariablesAsType;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * All "Notify customer: ..." tasks (job type: notify-customer).
 *
 * <p>Pattern shown: ONE worker serves several BPMN tasks. Each task sets a different
 * "template" task header in the diagram, and the worker reads it with @CustomHeaders.
 * The template also decides the order's final status in the database.
 */
@Component
public class NotificationWorker {

  private static final Logger LOG = LoggerFactory.getLogger(NotificationWorker.class);

  private final OrderService orders;

  public NotificationWorker(OrderService orders) {
    this.orders = orders;
  }

  @JobWorker(type = "notify-customer")
  public Map<String, Object> notifyCustomer(
      @VariablesAsType OrderVariables order,
      @CustomHeaders Map<String, String> headers,
      @Variable(name = "recalledSku", optional = true) String recalledSku,
      @Variable(name = "recallReason", optional = true) String recallReason) {

    String template = headers.getOrDefault("template", "GENERIC");
    Object missing = order.stockCheck() == null ? null : order.stockCheck().get("missingSkus");

    String text = switch (template) {
      case "OUT_OF_STOCK" -> "Sorry, these items of order %s are out of stock: %s."
          .formatted(order.orderId(), missing);
      case "ORDER_REJECTED" -> "Order %s was not approved. %s".formatted(
          order.orderId(), order.approvalComment() == null ? "" : order.approvalComment());
      case "PAYMENT_FAILED" -> "Payment for order %s was declined.".formatted(order.orderId());
      case "DELIVERY_DELAYED" -> "Order %s (tracking %s) is delayed. We're on it."
          .formatted(order.orderId(), order.trackingNumber());
      case "ORDER_COMPLETED" -> "Order %s was delivered. Thank you!".formatted(order.orderId());
      case "ORDER_CANCELLED" -> "Order %s was cancelled as requested%s.".formatted(order.orderId(),
          order.transactionId() == null ? "" : "; your payment will be refunded");
      case "ORDER_RECALLED" -> "Order %s was stopped because product %s was recalled (%s)%s."
          .formatted(order.orderId(), recalledSku, recallReason,
              order.transactionId() == null ? "" : "; your payment will be refunded");
      default -> "Update on order %s.".formatted(order.orderId());
    };

    // In a real app: send an email/SMS here (with the job key as deduplication id)
    if ("ORDER_RECALLED".equals(template) && recalledSku != null) {
      orders.recordRecall(order.orderId(), recalledSku);
    }
    orders.recordNotification(order.orderId(), template, order.amountUsd());
    LOG.info("[notify-customer] to={} template={} text=\"{}\"",
        order.customerEmail(), template, text);

    return Map.of("lastNotification", template);
  }
}
