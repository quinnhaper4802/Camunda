package com.example.orders.workers;

import com.example.orders.webhooks.Webhooks;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The jobs of webhook-delivery. A receiver that fails isn't an incident: the process waits and tries again. */
@Component
public class WebhookWorker {

  private static final Logger LOG = LoggerFactory.getLogger(WebhookWorker.class);
  static final int MAX_WAIT_SECONDS = 60;

  private final Webhooks webhooks;

  public WebhookWorker(Webhooks webhooks) {
    this.webhooks = webhooks;
  }

  @JobWorker(type = "webhook-deliver")
  public Map<String, Object> deliver(@Variable String deliveryId) {
    Webhooks.Attempt a = webhooks.attempt(deliveryId);
    if (!a.delivered()) {
      LOG.info("[webhooks] {} attempt {} failed: {}", deliveryId, a.attempt(), a.error());
    }
    Map<String, Object> out = new HashMap<>();
    out.put("delivered", a.delivered());
    out.put("retryable", a.retryable());
    out.put("attempt", a.attempt());
    out.put("lastStatusCode", a.statusCode());
    out.put("retryAfter", "PT" + waitSeconds(a.attempt()) + "S");
    return out;
  }

  @JobWorker(type = "webhook-give-up")
  public void giveUp(@Variable String deliveryId) {
    webhooks.giveUp(deliveryId);
    LOG.warn("[webhooks] gave up on {}", deliveryId);
  }

  /** 2, 4, 8, 16… seconds after attempt 1, 2, 3, 4…, at most a minute. */
  static long waitSeconds(int attempt) {
    return Math.min(MAX_WAIT_SECONDS, 1L << Math.min(attempt, 20));
  }
}
