package com.example.orders.api;

import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnService;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.support.SupportCaseService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The customer messages the job workers sent (the outbox), overall and per order, return, subscription or case. */
@Validated
@RestController
public class NotificationController {

  private final Outbox outbox;
  private final OrderService orders;
  private final ReturnService returns;
  private final SubscriptionService subscriptions;
  private final SupportCaseService cases;

  public NotificationController(Outbox outbox, OrderService orders, ReturnService returns,
      SubscriptionService subscriptions, SupportCaseService cases) {
    this.outbox = outbox;
    this.orders = orders;
    this.returns = returns;
    this.subscriptions = subscriptions;
    this.cases = cases;
  }

  @GetMapping("/notifications")
  public Outbox.Overview overview(
      @RequestParam(required = false) @Pattern(regexp = "ORDER|RETURN|SUBSCRIPTION|CASE|WAITLIST|FEEDBACK|SCHEDULE|DIGEST", message = "ORDER, RETURN, SUBSCRIPTION, CASE, WAITLIST, FEEDBACK, SCHEDULE or DIGEST") String subjectType,
      @RequestParam(required = false) @Pattern(regexp = "[A-Z_]{1,40}", message = "a template such as ORDER_COMPLETED") String template,
      @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
    return outbox.overview(subjectType, template, limit);
  }

  @GetMapping("/orders/{orderId}/notifications")
  public List<Outbox.Message> order(@PathVariable String orderId) {
    orders.get(orderId);
    return outbox.of("ORDER", orderId);
  }

  @GetMapping("/returns/{returnId}/notifications")
  public List<Outbox.Message> returned(@PathVariable String returnId) {
    returns.get(returnId);
    return outbox.of("RETURN", returnId);
  }

  @GetMapping("/subscriptions/{subscriptionId}/notifications")
  public List<Outbox.Message> subscription(@PathVariable String subscriptionId) {
    subscriptions.get(subscriptionId);
    return outbox.of("SUBSCRIPTION", subscriptionId);
  }

  @GetMapping("/support-cases/{caseId}/notifications")
  public List<Outbox.Message> supportCase(@PathVariable String caseId) {
    cases.get(caseId);
    return outbox.of("CASE", caseId);
  }
}
