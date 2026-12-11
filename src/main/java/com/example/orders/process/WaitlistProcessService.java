package com.example.orders.process;

import com.example.orders.waitlist.Waitlist;
import com.example.orders.waitlist.Waitlist.Entry;
import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Starts waitlist-process for a customer, and tells the waiting instances when their product is back:
 * one message per instance, because a message is correlated to at most one instance of a process.
 */
@Service
public class WaitlistProcessService {

  public static final String PROCESS_ID = "waitlist-process";
  static final String BACK_IN_STOCK = "ProductBackInStock";
  static final String LEFT = "WaitlistLeft";
  /** Long enough for an instance that is still sending its confirmation to reach the gateway. */
  static final Duration TTL = Duration.ofHours(1);
  private static final Logger LOG = LoggerFactory.getLogger(WaitlistProcessService.class);

  private final CamundaClient camunda;
  private final Waitlist waitlist;

  public WaitlistProcessService(CamundaClient camunda, Waitlist waitlist) {
    this.camunda = camunda;
    this.waitlist = waitlist;
  }

  public Entry join(String sku, String email, int days) {
    Entry e = waitlist.join(sku, email, days);
    try {
      long key = camunda.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion()
          .variables(Map.of("waitlistId", e.waitlistId(), "sku", e.sku(),
              "productName", e.productName() == null ? e.sku() : e.productName(),
              "customerEmail", e.customerEmail(), "waitUntil", e.waitUntil().toString()))
          .send().join().getProcessInstanceKey();
      waitlist.started(e.waitlistId(), key);
      return waitlist.get(e.waitlistId());
    } catch (RuntimeException ex) {
      waitlist.notStarted(e.waitlistId());
      throw ex;
    }
  }

  public void leave(String waitlistId) {
    waitlist.checkLeaving(waitlistId);
    publish(LEFT, waitlistId, Map.of());
  }

  /** Every few seconds: the waiting customers whose product can be sold again are told, oldest first. */
  @Scheduled(initialDelayString = "${app.waitlist.first-after:15s}", fixedDelayString = "${app.waitlist.check-every:5s}")
  public void tellWaiting() {
    try {
      for (var back : waitlist.backInStock()) {
        String id = back.getKey().getWaitlistId();
        publish(BACK_IN_STOCK, id, Map.of("stockWhenBack", back.getValue()));
        waitlist.toldCamunda(id, back.getValue());
        LOG.info("[waitlist] {} is back in stock ({}): told {}", back.getKey().getSku(), back.getValue(), id);
      }
    } catch (RuntimeException e) {
      LOG.warn("[waitlist] could not tell the waiting customers: {}", e.getMessage());
    }
  }

  private void publish(String message, String waitlistId, Map<String, Object> variables) {
    camunda.newPublishMessageCommand().messageName(message).correlationKey(waitlistId).timeToLive(TTL)
        .messageId(message + ":" + waitlistId) // published twice (a retry after a crash): Camunda keeps one
        .variables(variables).send().join();
  }
}
