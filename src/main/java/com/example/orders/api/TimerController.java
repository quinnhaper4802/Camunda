package com.example.orders.api;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.TimerSchedule;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import java.util.ArrayList;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The timers waiting in running instances and when they fire. */
@RestController
public class TimerController {

  private final TimerSchedule timers;
  private final OrderService orders;
  private final CamundaClient camunda;

  public TimerController(TimerSchedule timers, OrderService orders, CamundaClient camunda) {
    this.timers = timers;
    this.orders = orders;
    this.camunda = camunda;
  }

  @GetMapping("/ops/timers")
  public TimerSchedule.Overview overview() {
    return timers.overview();
  }

  /** The order's timers: in its order-process instance and in the shipping instance it called. */
  @GetMapping("/orders/{orderId}/timers")
  public List<TimerSchedule.Timer> order(@PathVariable String orderId) {
    OrderEntity order = orders.get(orderId);
    if (order.getProcessInstanceKey() == null) {
      return List.of();
    }
    List<Long> keys = new ArrayList<>();
    keys.add(order.getProcessInstanceKey());
    camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(order.getProcessInstanceKey()).state(ProcessInstanceState.ACTIVE))
        .send().join().items()
        .forEach(pi -> keys.add(pi.getProcessInstanceKey()));
    return timers.of(keys);
  }
}
