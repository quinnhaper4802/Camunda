package com.example.orders.process;

import com.example.orders.config.AppProperties;
import com.example.orders.model.OrderItem;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionStatus;
import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** What this app asks of Camunda for subscriptions: start subscription-process, send the customer's requests. */
@Service
public class SubscriptionProcessService {

  public static final String PROCESS_ID = "subscription-process";

  /**
   * Customer requests are buffered this long: if the process is busy placing an order (which can
   * take until the delivery is confirmed), the message waits and is picked up at the next wait.
   */
  static final Duration REQUEST_TTL = Duration.ofDays(1);

  private final CamundaClient camunda;
  private final AppProperties properties;

  public SubscriptionProcessService(CamundaClient camunda, AppProperties properties) {
    this.camunda = camunda;
    this.properties = properties;
  }

  public long start(SubscriptionEntity s, List<OrderItem> items) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("subscriptionId", s.getSubscriptionId());
    variables.put("customerEmail", s.getCustomerEmail());
    variables.put("customerTier", s.getCustomerTier());
    variables.put("amount", s.getAmount().doubleValue());
    variables.put("items", items);
    variables.put("paymentMethod", s.getPaymentMethod());
    variables.put("interval", s.getInterval());
    variables.put("aiModel", properties.ai().model());
    variables.put("nextDeliveryAt", s.getNextDeliveryAt().toString());
    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /** Sends SKIP, PAUSE, RESUME or CANCEL as the message the process waits for. */
  public long request(String subscriptionId, String action) {
    String message = switch (action) {
      case SubscriptionStatus.SKIP -> "SubscriptionSkip";
      case SubscriptionStatus.PAUSE -> "SubscriptionPause";
      case SubscriptionStatus.RESUME -> "SubscriptionResume";
      case SubscriptionStatus.CANCEL -> "SubscriptionCancel";
      default -> throw new IllegalArgumentException("Unknown action " + action);
    };
    return camunda.newPublishMessageCommand()
        .messageName(message)
        .correlationKey(subscriptionId)
        .timeToLive(REQUEST_TTL)
        .send()
        .join()
        .getMessageKey();
  }
}
