package com.example.orders.process;

import com.example.orders.model.OrderRequest;
import com.example.orders.scheduled.ScheduledOrders;
import com.example.orders.scheduled.ScheduledOrders.View;
import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Starts and cancels scheduled-order instances. */
@Service
public class ScheduledOrderProcessService {

  public static final String PROCESS_ID = "scheduled-order";
  static final String CANCELLED = "ScheduledOrderCancelled";

  private final CamundaClient camunda;
  private final ScheduledOrders scheduled;
  private final OrderPlacement placement;

  public ScheduledOrderProcessService(CamundaClient camunda, ScheduledOrders scheduled, OrderPlacement placement) {
    this.camunda = camunda;
    this.scheduled = scheduled;
    this.placement = placement;
  }

  /** Checks the order now (400 like POST /orders), then waits in Camunda until placeAt. */
  public View schedule(OrderRequest order, Instant placeAt, String by) {
    placement.check(order);
    View v = scheduled.create(order, placeAt, by);
    try {
      long key = camunda.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion()
          .variables(Map.of("scheduleId", v.scheduleId(), "customerEmail", v.customerEmail(),
              "amount", v.amount(), "placeAt", v.placeAt().toString()))
          .send().join().getProcessInstanceKey();
      scheduled.started(v.scheduleId(), key);
      return scheduled.get(v.scheduleId());
    } catch (RuntimeException e) {
      scheduled.notStarted(v.scheduleId());
      throw e;
    }
  }

  /** 409 unless it still waits; the instance takes the cancel path at its gateway. */
  public void cancel(String scheduleId) {
    scheduled.checkCancelling(scheduleId);
    camunda.newPublishMessageCommand().messageName(CANCELLED).correlationKey(scheduleId)
        .timeToLive(Duration.ofHours(1)).messageId(CANCELLED + ":" + scheduleId).send().join();
  }
}
