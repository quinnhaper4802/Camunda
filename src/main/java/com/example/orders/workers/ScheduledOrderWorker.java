package com.example.orders.workers;

import com.example.orders.giftcards.InvalidGiftCardException;
import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderRepository;
import com.example.orders.process.OrderPlacement;
import com.example.orders.promotions.InvalidPromoCodeException;
import com.example.orders.recall.RecalledProductException;
import com.example.orders.scheduled.ScheduledOrderEntity.Status;
import com.example.orders.scheduled.ScheduledOrders;
import com.example.orders.scheduled.ScheduledOrders.View;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.exception.CamundaError;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The jobs of scheduled-order. */
@Component
public class ScheduledOrderWorker {

  private static final Logger LOG = LoggerFactory.getLogger(ScheduledOrderWorker.class);
  static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", Locale.ENGLISH).withZone(ZoneOffset.UTC);

  private final ScheduledOrders scheduled;
  private final OrderPlacement placement;
  private final OrderRepository orders;
  private final Outbox outbox;

  public ScheduledOrderWorker(ScheduledOrders scheduled, OrderPlacement placement, OrderRepository orders, Outbox outbox) {
    this.scheduled = scheduled;
    this.placement = placement;
    this.orders = orders;
    this.outbox = outbox;
  }

  /** Places the order once; a refusal (recalled product, code no longer valid) is the BPMN error PLACE_REFUSED. */
  @JobWorker(type = "scheduled-order-place")
  public Map<String, Object> place(@Variable String scheduleId) {
    View v = scheduled.get(scheduleId);
    String orderId = scheduled.orderIdFor(scheduleId);
    if (v.status() != Status.PLACED && orders.findById(orderId).map(o -> o.getProcessInstanceKey() == null).orElse(true)) {
      try {
        placement.check(v.order());
      } catch (RecalledProductException | InvalidPromoCodeException | InvalidGiftCardException e) {
        scheduled.ended(scheduleId, Status.REFUSED, e.getMessage());
        throw CamundaError.bpmnError("PLACE_REFUSED", e.getMessage(), Map.of("refusedBecause", String.valueOf(e.getMessage())));
      }
      placement.place(orderId, "scheduled", v.order());
      LOG.info("[scheduled] {} placed as {}", scheduleId, orderId);
    }
    scheduled.ended(scheduleId, Status.PLACED, null);
    return Map.of("orderId", orderId);
  }

  @JobWorker(type = "scheduled-order-notify")
  public void notify(ActivatedJob job, @Variable String scheduleId, @CustomHeaders Map<String, String> headers) {
    String template = headers.getOrDefault("template", "GENERIC");
    if ("ORDER_SCHEDULE_CANCELLED".equals(template)) {
      scheduled.ended(scheduleId, Status.CANCELLED, "cancelled before " + WHEN.format(scheduled.get(scheduleId).placeAt()));
    }
    View v = scheduled.get(scheduleId);
    outbox.send(job, "SCHEDULE", scheduleId, v.customerEmail(), template, text(template, v));
  }

  static String text(String template, View v) {
    String what = "your order of %s EUR".formatted(v.amount().toPlainString());
    return switch (template) {
      case "ORDER_SCHEDULED" -> "We'll place %s on %s. You can still cancel it until then.".formatted(what, WHEN.format(v.placeAt()));
      case "ORDER_SCHEDULE_CANCELLED" -> "Cancelled: %s planned for %s won't be placed.".formatted(what, WHEN.format(v.placeAt()));
      case "ORDER_SCHEDULE_FAILED" -> "We couldn't place %s planned for %s: %s.".formatted(what, WHEN.format(v.placeAt()), v.reason());
      default -> "About " + what + ".";
    };
  }
}
