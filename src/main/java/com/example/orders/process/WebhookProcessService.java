package com.example.orders.process;

import com.example.orders.notifications.NotificationEntity;
import com.example.orders.notifications.NotificationRepository;
import com.example.orders.webhooks.WebhookEndpointEntity;
import com.example.orders.webhooks.Webhooks;
import io.camunda.client.CamundaClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Hands every customer message an endpoint wants to a webhook-delivery instance of its own: the instance sends,
 * waits and tries again, so a receiver that is down for a while still gets everything, in Camunda's time.
 */
@Service
public class WebhookProcessService {

  public static final String PROCESS_ID = "webhook-delivery";
  static final int BATCH = 100;
  private static final Logger LOG = LoggerFactory.getLogger(WebhookProcessService.class);

  private final CamundaClient camunda;
  private final Webhooks webhooks;
  private final NotificationRepository notifications;
  private final int maxAttempts;

  public WebhookProcessService(CamundaClient camunda, Webhooks webhooks, NotificationRepository notifications,
      @Value("${app.webhooks.max-attempts:5}") int maxAttempts) {
    this.camunda = camunda;
    this.webhooks = webhooks;
    this.notifications = notifications;
    this.maxAttempts = maxAttempts;
  }

  @Scheduled(initialDelayString = "${app.webhooks.first-after:15s}", fixedDelayString = "${app.webhooks.check-every:3s}")
  public void dispatch() {
    for (WebhookEndpointEntity endpoint : webhooks.active()) {
      try {
        dispatch(endpoint);
      } catch (RuntimeException e) {
        LOG.warn("[webhooks] {}: {}", endpoint.getEndpointId(), e.getMessage());
      }
    }
  }

  /** The cursor only moves past messages whose delivery started, so nothing is skipped when Camunda is away. */
  void dispatch(WebhookEndpointEntity endpoint) {
    List<NotificationEntity> found = notifications.findBySentAtGreaterThanEqualOrderBySentAtAsc(endpoint.getCursorAt(), PageRequest.of(0, BATCH));
    Instant cursor = endpoint.getCursorAt();
    for (NotificationEntity n : found) {
      if (endpoint.wants(n.getTemplate())) {
        String id = webhooks.queue(endpoint, n);
        if (id != null) {
          try {
            long key = camunda.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion()
                .variables(Map.of("deliveryId", id, "endpointId", endpoint.getEndpointId(), "event", n.getTemplate(),
                    "subjectId", n.getSubjectId(), "maxAttempts", maxAttempts))
                .send().join().getProcessInstanceKey();
            webhooks.started(id, key);
          } catch (RuntimeException e) {
            webhooks.notStarted(id);
            webhooks.moveCursor(endpoint.getEndpointId(), cursor);
            throw e;
          }
        }
      }
      cursor = n.getSentAt();
    }
    // Messages of the same instant as the last one are looked at again next time; queue() skips the known ones
    webhooks.moveCursor(endpoint.getEndpointId(), cursor);
  }
}
