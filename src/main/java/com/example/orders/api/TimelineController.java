package com.example.orders.api;

import com.example.orders.order.OrderService;
import com.example.orders.process.Timeline;
import com.example.orders.returns.ReturnService;
import com.example.orders.support.SupportCaseService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Step-by-step history with durations of an order, a return or a support case (and what they called). */
@RestController
public class TimelineController {

  private final Timeline timeline;
  private final OrderService orders;
  private final ReturnService returns;
  private final SupportCaseService cases;

  public TimelineController(Timeline timeline, OrderService orders, ReturnService returns, SupportCaseService cases) {
    this.timeline = timeline;
    this.orders = orders;
    this.returns = returns;
    this.cases = cases;
  }

  @GetMapping("/orders/{orderId}/timeline")
  public Timeline.View order(@PathVariable String orderId) {
    return timeline.of(orders.get(orderId).getProcessInstanceKey());
  }

  @GetMapping("/returns/{returnId}/timeline")
  public Timeline.View returned(@PathVariable String returnId) {
    return timeline.of(returns.get(returnId).getProcessInstanceKey());
  }

  @GetMapping("/support-cases/{caseId}/timeline")
  public Timeline.View supportCase(@PathVariable String caseId) {
    return timeline.of(cases.get(caseId).getProcessInstanceKey());
  }
}
