package com.example.orders.workers;

import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.subscriptions.SubscriptionService.Decision;
import com.example.orders.notifications.Outbox;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service tasks of subscription-process. Dates go to the process as ISO-8601 text, which the
 * "Next delivery date" timer reads (timeDate = nextDeliveryAt).
 */
@Component
public class SubscriptionWorker {

  private static final Logger LOG = LoggerFactory.getLogger(SubscriptionWorker.class);

  private final SubscriptionService subscriptions;
  private final Outbox outbox;

  public SubscriptionWorker(SubscriptionService subscriptions, Outbox outbox) {
    this.subscriptions = subscriptions;
    this.outbox = outbox;
  }

  /** "Prepare order": the order id for this cycle; the call activity passes it to order-process. */
  @JobWorker(type = "subscription-prepare-order")
  public Map<String, Object> prepareOrder(@Variable String subscriptionId) {
    String orderId = subscriptions.prepareOrder(subscriptionId);
    LOG.info("[subscription-prepare-order] subscription={} order={}", subscriptionId, orderId);
    return Map.of("orderId", orderId);
  }

  @JobWorker(type = "subscription-record-order")
  public Map<String, Object> recordOrder(@Variable String subscriptionId) {
    Decision d = subscriptions.recordOrder(subscriptionId);
    return Map.of("subscriptionNext", d.next(), "nextDeliveryAt", d.nextDeliveryAt().toString(),
        "ordersPlaced", d.ordersPlaced(), "ordersDelivered", d.ordersDelivered());
  }

  @JobWorker(type = "subscription-skip")
  public Map<String, Object> skip(@Variable String subscriptionId) {
    return Map.of("nextDeliveryAt", subscriptions.skip(subscriptionId).toString());
  }

  @JobWorker(type = "subscription-pause")
  public void pause(@Variable String subscriptionId) {
    subscriptions.pause(subscriptionId);
  }

  @JobWorker(type = "subscription-resume")
  public Map<String, Object> resume(@Variable String subscriptionId) {
    return Map.of("nextDeliveryAt", subscriptions.resume(subscriptionId).toString());
  }

  /** All "Notify customer: subscription ..." tasks, told apart by the "template" header. */
  @JobWorker(type = "notify-subscription")
  public void notifySubscription(ActivatedJob job, @Variable String subscriptionId,
      @CustomHeaders Map<String, String> headers) {
    String template = headers.getOrDefault("template", "GENERIC");
    SubscriptionEntity s = subscriptions.recordNotification(subscriptionId, template);
    String text = switch (template) {
      case "SUBSCRIPTION_CANCELLED" -> "Your subscription %s is cancelled. No more orders will be placed.";
      case "SUBSCRIPTION_COMPLETED" -> "Your subscription %s is complete: all deliveries were placed.";
      case "SUBSCRIPTION_STOPPED" -> "Your subscription %s was stopped because the last two orders didn't go through.";
      default -> "Update on your subscription %s.";
    };
    outbox.send(job, "SUBSCRIPTION", subscriptionId, s.getCustomerEmail(), template, text.formatted(subscriptionId));
  }
}
