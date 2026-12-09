package com.example.orders.workers;

import com.example.orders.model.ReturnVariables;
import com.example.orders.returns.ReturnService;
import com.example.orders.returns.ReturnService.Refund;
import com.example.orders.notifications.Outbox;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.annotation.VariablesAsType;
import io.camunda.client.api.response.ActivatedJob;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service tasks of return-process. Every one is idempotent per return, because a job can run
 * twice (e.g. the worker crashed after doing the work but before completing the job).
 */
@Component
public class ReturnWorker {

  private static final Logger LOG = LoggerFactory.getLogger(ReturnWorker.class);

  private final ReturnService returns;
  private final Outbox outbox;

  public ReturnWorker(ReturnService returns, Outbox outbox) {
    this.returns = returns;
    this.outbox = outbox;
  }

  /** "Create return label": in a real app, a call to the carrier's label API. */
  @JobWorker(type = "create-return-label")
  public Map<String, Object> createReturnLabel(@Variable String returnId) {
    String label = returns.recordLabel(returnId,
        "RL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
    LOG.info("[create-return-label] return={} label={}", returnId, label);
    return Map.of("returnLabel", label);
  }

  /** "Refund customer": refunds the order amount once per return. */
  @JobWorker(type = "refund-return")
  public Map<String, Object> refundReturn(@Variable String returnId) {
    Refund refund = returns.refund(returnId);
    return Map.of("refundId", refund.refundId(), "refundAmount", refund.amount(),
        "giftCardRefund", refund.giftCardRefund() == null ? java.math.BigDecimal.ZERO : refund.giftCardRefund());
  }

  /** "Put item back in stock": only for items that can be sold again (not DAMAGED). */
  @JobWorker(type = "return-to-stock")
  public Map<String, Object> returnToStock(@Variable String returnId) {
    Map<String, Integer> added = returns.restockReturnedItems(returnId);
    return Map.of("restockedItems", added);
  }

  /** All "Notify customer: ..." tasks of the return, told apart by the "template" header. */
  @JobWorker(type = "notify-return")
  public Map<String, Object> notifyReturn(
      ActivatedJob job,
      @VariablesAsType ReturnVariables ret,
      @CustomHeaders Map<String, String> headers) {

    String template = headers.getOrDefault("template", "GENERIC");
    String text = switch (template) {
      case "RETURN_LABEL" -> "Your return %s for order %s is registered. Print label %s and send the item back."
          .formatted(ret.returnId(), ret.orderId(), ret.returnLabel());
      case "RETURN_REFUNDED" -> ret.giftCardRefund() != null && ret.giftCardRefund() > 0
          ? "We received return %s and refunded %s EUR: %s EUR back on your gift card, the rest to your card (refund %s)."
              .formatted(ret.returnId(), ret.refundAmount(), ret.giftCardRefund(), ret.refundId())
          : "We received return %s and refunded %s EUR (refund %s)."
              .formatted(ret.returnId(), ret.refundAmount(), ret.refundId());
      case "RETURN_REJECTED" -> "Return %s was not accepted after inspection. %s"
          .formatted(ret.returnId(), ret.inspectionNote() == null ? "" : ret.inspectionNote());
      case "RETURN_EXPIRED" -> "Return %s was closed: the item didn't arrive in time."
          .formatted(ret.returnId());
      default -> "Update on return %s.".formatted(ret.returnId());
    };

    returns.recordNotification(ret.returnId(), template, ret.condition(), ret.inspectionNote());
    outbox.send(job, "RETURN", ret.returnId(), ret.customerEmail(), template, text);

    Map<String, Object> result = new HashMap<>();
    result.put("lastNotification", template);
    return result;
  }
}
