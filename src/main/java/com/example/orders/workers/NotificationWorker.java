package com.example.orders.workers;

import com.example.orders.process.FeedbackProcessService;

import com.example.orders.model.OrderVariables;
import com.example.orders.order.OrderService;
import com.example.orders.notifications.Outbox;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.annotation.VariablesAsType;
import io.camunda.client.api.response.ActivatedJob;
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
  private final Outbox outbox;
  private final FeedbackProcessService feedback;

  public NotificationWorker(OrderService orders, Outbox outbox, FeedbackProcessService feedback) {
    this.orders = orders;
    this.outbox = outbox;
    this.feedback = feedback;
  }

  @JobWorker(type = "notify-customer")
  public Map<String, Object> notifyCustomer(
      ActivatedJob job,
      @VariablesAsType OrderVariables order,
      @CustomHeaders Map<String, String> headers,
      @Variable(name = "recalledSku", optional = true) String recalledSku,
      @Variable(name = "recallReason", optional = true) String recallReason,
      @Variable(name = "backorderUntil", optional = true) String backorderUntil,
      @Variable(name = "backorderWaits", optional = true) Integer backorderWaits) {

    String template = headers.getOrDefault("template", "GENERIC");
    Object missing = order.stockCheck() == null ? null : order.stockCheck().get("missingSkus");

    String text = switch (template) {
      case "OUT_OF_STOCK" -> "Sorry, these items of order %s are out of stock: %s."
          .formatted(order.orderId(), missing);
      case "ORDER_BACKORDERED" -> ("Some items of order %s are out of stock: %s. We ordered them and"
          + " will continue as soon as they arrive (if they are not here by %s, the order is cancelled).")
          .formatted(order.orderId(), missing, backorderUntil);
      case "ORDER_REJECTED" -> "Order %s was not approved. %s".formatted(
          order.orderId(), order.approvalComment() == null ? "" : order.approvalComment());
      case "ORDER_BLOCKED" -> "We could not accept order %s. Please contact our support team."
          .formatted(order.orderId());
      case "PAYMENT_FAILED" -> "Payment for order %s was declined.".formatted(order.orderId());
      case "DELIVERY_DELAYED" -> order.trackingNumber() == null
          ? "Order %s is delayed. We're on it.".formatted(order.orderId())
          : "Order %s (tracking %s) is delayed. We're on it.".formatted(order.orderId(), order.trackingNumber());
      case "ORDER_COMPLETED" -> "Order %s was delivered. Thank you!".formatted(order.orderId());
      case "ADDRESS_CHANGED" -> "Order %s will be delivered to: %s".formatted(order.orderId(), order.shippingAddress());
      case "ADDRESS_CHANGE_REFUSED" -> ("We could not change the delivery address of order %s: the parcel is"
          + " already on its way to %s.").formatted(order.orderId(), order.shippingAddress());
      case "ORDER_CANCELLED" -> "Order %s was cancelled as requested%s.".formatted(order.orderId(),
          order.transactionId() == null ? "" : "; your payment will be refunded");
      case "ORDER_RECALLED" -> "Order %s was stopped because product %s was recalled (%s)%s."
          .formatted(order.orderId(), recalledSku, recallReason,
              order.transactionId() == null ? "" : "; your payment will be refunded");
      default -> "Update on order %s.".formatted(order.orderId());
    };

    if ("ORDER_BACKORDERED".equals(template) && backorderWaits != null && backorderWaits > 1) {
      // Waits again (the delivery was not enough): the customer already knows, don't repeat it
      LOG.info("[notify-customer] order {} waits again for {}: customer already told", order.orderId(), missing);
      return Map.of("lastNotification", template);
    }

    if ("ORDER_RECALLED".equals(template) && recalledSku != null) {
      orders.recordRecall(order.orderId(), recalledSku);
    }
    orders.recordNotification(order.orderId(), template, order.amountUsd());
    // The outbox sends it once per job (the job key is the deduplication id)
    boolean sent = outbox.send(job, "ORDER", order.orderId(), order.customerEmail(), template, text);
    if (sent && "ORDER_COMPLETED".equals(template)) {
      // Starts feedback-process (message start event): only the first time, not when the job comes again
      feedback.orderDelivered(order.orderId(), order.customerEmail(), order.customerTier());
    }

    return Map.of("lastNotification", template);
  }
}
