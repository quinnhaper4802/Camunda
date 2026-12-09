package com.example.orders.returns;

import com.example.orders.config.AppProperties;
import com.example.orders.giftcards.GiftCardService;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * All reads and writes of returns. The rules for when a return may be requested live here;
 * the steps after that are driven by return-process. Every write a job worker makes is
 * idempotent, because Camunda delivers each job at least once.
 */
@Service
public class ReturnService {

  private static final Logger LOG = LoggerFactory.getLogger(ReturnService.class);

  private final ReturnRepository repository;
  private final OrderService orders;
  private final InventoryService inventory;
  private final AppProperties properties;
  private final GiftCardService giftCards;
  private final com.example.orders.support.SupportActionRepository supportSteps;

  public ReturnService(ReturnRepository repository, OrderService orders, InventoryService inventory,
      AppProperties properties, GiftCardService giftCards,
      com.example.orders.support.SupportActionRepository supportSteps) {
    this.repository = repository;
    this.orders = orders;
    this.inventory = inventory;
    this.properties = properties;
    this.giftCards = giftCards;
    this.supportSteps = supportSteps;
  }

  /** What the refund step booked: the whole amount, and the part that went back on the gift card. */
  public record Refund(String refundId, BigDecimal amount, BigDecimal giftCardRefund) {}

  /**
   * Opens a return for a delivered order.
   *
   * @throws ReturnConflictException if the order isn't delivered, the return window has closed,
   *     or the order already has an open, refunded or rejected return
   */
  @Transactional
  public ReturnEntity open(String orderId, String reason, String comment) {
    OrderEntity order = orders.getForUpdate(orderId); // 404 if unknown; serializes concurrent requests
    if (order.getStatus() != OrderStatus.COMPLETED) {
      throw new ReturnConflictException("Order " + orderId + " can't be returned: it is "
          + order.getStatus() + ", and only delivered (COMPLETED) orders can be returned.");
    }
    Instant windowEnd = windowEnd(order);
    if (Instant.now().isAfter(windowEnd)) {
      throw new ReturnConflictException("The return window of order " + orderId + " closed on "
          + windowEnd + ".");
    }
    for (ReturnEntity earlier : repository.findByOrderIdOrderByCreatedAtDesc(orderId)) {
      if (earlier.getStatus() != ReturnStatus.EXPIRED) { // an expired return may be requested again
        throw new ReturnConflictException("Order " + orderId + " already has return "
            + earlier.getReturnId() + " (" + earlier.getStatus() + ").");
      }
    }
    String returnId = "RET-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    ReturnEntity created = repository.save(new ReturnEntity(returnId, orderId, reason, comment));
    LOG.info("[returns] {} opened for order {} (reason {})", returnId, orderId, reason);
    return created;
  }

  /** Reason of the free returns a product recall opens. */
  public static final String RECALL_REASON = "PRODUCT_RECALL";

  /**
   * Opens a free return for a delivered order that contains a recalled product. The return
   * window doesn't apply. Idempotent: returns the recall return opened earlier, or null if the
   * order isn't delivered or already has another return (open, refunded or rejected).
   */
  @Transactional
  public ReturnEntity openForRecall(String orderId, String recallId) {
    OrderEntity order = orders.getForUpdate(orderId);
    if (order.getStatus() != OrderStatus.COMPLETED) {
      return null;
    }
    for (ReturnEntity earlier : repository.findByOrderIdOrderByCreatedAtDesc(orderId)) {
      if (earlier.getStatus() != ReturnStatus.EXPIRED) {
        return RECALL_REASON.equals(earlier.getReason()) ? earlier : null;
      }
    }
    String returnId = "RET-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    ReturnEntity created = repository.save(new ReturnEntity(returnId, orderId, RECALL_REASON,
        "Free return because of recall " + recallId));
    LOG.info("[returns] {} opened for order {} (recall {})", returnId, orderId, recallId);
    return created;
  }

  /** When the return window of a delivered order ends (null if the order isn't delivered). */
  public Instant windowEnd(OrderEntity order) {
    if (order.getStatus() != OrderStatus.COMPLETED) {
      return null;
    }
    // Orders completed before the completedAt column existed fall back to their last update
    Instant delivered = order.getCompletedAt() != null ? order.getCompletedAt() : order.getUpdatedAt();
    return delivered.plus(properties.returns().window());
  }

  @Transactional
  public void attachProcess(String returnId, long processInstanceKey) {
    ReturnEntity r = getForUpdate(returnId); // the first job of the process may write at the same time
    if (r.getProcessInstanceKey() == null) {
      r.setProcessInstanceKey(processInstanceKey);
    }
  }

  @Transactional(readOnly = true)
  public ReturnEntity get(String returnId) {
    return repository.findById(returnId).orElseThrow(() -> new ReturnNotFoundException(returnId));
  }

  /**
   * Reads a return and locks its row until the transaction ends. Writers lock first, so the API
   * and a job worker updating the same return wait for each other instead of failing with an
   * optimistic locking error.
   */
  private ReturnEntity getForUpdate(String returnId) {
    return repository.findForUpdate(returnId).orElseThrow(() -> new ReturnNotFoundException(returnId));
  }

  @Transactional(readOnly = true)
  public List<ReturnEntity> latest(int limit) {
    return repository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit));
  }

  @Transactional(readOnly = true)
  public List<ReturnEntity> forOrder(String orderId) {
    return repository.findByOrderIdOrderByCreatedAtDesc(orderId);
  }

  /** Stores the return label; a retried job gets the label of the first attempt. */
  @Transactional
  public String recordLabel(String returnId, String label) {
    ReturnEntity r = getForUpdate(returnId);
    if (r.getReturnLabel() == null) {
      r.setReturnLabel(label);
    }
    return r.getReturnLabel();
  }

  /**
   * Checks that the return is in the expected status before an API action.
   *
   * @throws ReturnConflictException otherwise
   */
  @Transactional(readOnly = true)
  public ReturnEntity requireStatus(String returnId, ReturnStatus expected, String action) {
    ReturnEntity r = get(returnId);
    if (r.getStatus() != expected) {
      throw new ReturnConflictException("Cannot " + action + " return " + returnId + ": it is "
          + r.getStatus() + ", not " + expected + ".");
    }
    return r;
  }

  /** The parcel arrived at the warehouse: AWAITING_ITEM → INSPECTING (no change otherwise). */
  @Transactional
  public void markItemReceived(String returnId) {
    ReturnEntity r = getForUpdate(returnId);
    if (r.getStatus() == ReturnStatus.AWAITING_ITEM) {
      r.setStatus(ReturnStatus.INSPECTING);
    }
  }

  /**
   * Refunds the order amount once; a retried job gets the refund of the first attempt. The part
   * the order paid with a gift card goes back on that gift card, the rest to the payment card.
   */
  @Transactional
  public Refund refund(String returnId) {
    ReturnEntity r = repository.findForUpdate(returnId)
        .orElseThrow(() -> new ReturnNotFoundException(returnId));
    if (r.getRefundId() == null) {
      // What the customer paid, less what a support case already refunded on this order
      BigDecimal paid = orders.get(r.getOrderId()).getAmountToPay()
          .subtract(supportSteps.refundedForOrder(r.getOrderId())).max(BigDecimal.ZERO);
      BigDecimal toGiftCard = giftCards.creditReturn(r.getOrderId(), paid);
      // In a real app: call the payment provider's refund API with returnId as idempotency key
      r.setRefundId("RF-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
      r.setRefundAmount(paid);
      r.setGiftCardRefund(toGiftCard);
      LOG.info("[returns] {} refunded {} EUR ({} to the gift card), refund={}", returnId, paid, toGiftCard,
          r.getRefundId());
    }
    return new Refund(r.getRefundId(), r.getRefundAmount(), r.getGiftCardRefund());
  }

  /** Puts the returned items back in stock, once. Returns the quantity added per SKU. */
  @Transactional
  public Map<String, Integer> restockReturnedItems(String returnId) {
    ReturnEntity r = repository.findForUpdate(returnId)
        .orElseThrow(() -> new ReturnNotFoundException(returnId));
    if (r.isRestocked()) {
      return Map.of();
    }
    Map<String, Integer> added = inventory.returnToStock(r.getOrderId());
    r.setRestocked(true);
    LOG.info("[returns] {} put back in stock: {}", returnId, added);
    return added;
  }

  /**
   * A "notify-return" task ran: store the template, the inspection result and the status it
   * means. Status only moves forward, so a late or retried job can't undo a newer one.
   */
  @Transactional
  public void recordNotification(String returnId, String template, String condition, String note) {
    ReturnEntity r = getForUpdate(returnId);
    r.setLastNotification(template);
    if (condition != null) r.setCondition(condition);
    if (note != null && !note.isBlank()) r.setInspectionNote(note);
    ReturnStatus next = ReturnStatus.fromNotificationTemplate(template);
    if (next != null && !r.getStatus().isFinal() && next.ordinal() > r.getStatus().ordinal()) {
      r.setStatus(next);
    }
  }
}
