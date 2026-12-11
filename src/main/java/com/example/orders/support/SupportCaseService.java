package com.example.orders.support;

import com.example.orders.giftcards.GiftCardService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnRepository;
import com.example.orders.returns.ReturnStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * All reads and writes of support cases, and the rules for which step an agent may start.
 *
 * <p>The rules are checked twice: here when the agent asks (so the API can answer 409 at once),
 * and again by the job worker when the step runs, because two steps can be started at the same
 * time and Camunda delivers each job at least once. Every worker write is idempotent per action.
 */
@Service
public class SupportCaseService {

  private static final Logger LOG = LoggerFactory.getLogger(SupportCaseService.class);

  public static final String REFUND = "REFUND";
  public static final String REPLACEMENT = "REPLACEMENT";
  public static final String GIFT_CARD = "GIFT_CARD";
  public static final String CALLBACK = "CALLBACK";
  public static final String CLOSE = "CLOSE";

  /** Goodwill gift cards per case add up to at most this. */
  public static final BigDecimal GIFT_CARD_LIMIT = new BigDecimal("50.00");

  /** Order states in which the customer has paid (and nothing was refunded by a cancellation). */
  private static final Set<OrderStatus> PAID = EnumSet.of(
      OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELAYED, OrderStatus.COMPLETED);
  /** Order states in which the parcel has left the warehouse. */
  private static final Set<OrderStatus> SHIPPED = EnumSet.of(
      OrderStatus.SHIPPED, OrderStatus.DELAYED, OrderStatus.COMPLETED);

  private final SupportCaseRepository cases;
  private final SupportActionRepository actions;
  private final OrderService orders;
  private final ReturnRepository returns;
  private final GiftCardService giftCards;

  public SupportCaseService(SupportCaseRepository cases, SupportActionRepository actions, OrderService orders,
      ReturnRepository returns, GiftCardService giftCards) {
    this.cases = cases;
    this.actions = actions;
    this.orders = orders;
    this.returns = returns;
    this.giftCards = giftCards;
  }

  /** What the agent may still do in a case: shown in the dashboard, enforced on every request. */
  public record Limits(BigDecimal refundable, BigDecimal giftCardLeft, boolean canReplace, boolean callOpen) {}

  /**
   * The steps a new case starts with by itself, before an agent picks any (the ad-hoc
   * sub-process's activeElementsCollection). A late delivery always gets a call back.
   */
  public static List<String> initialSteps(String topic) {
    return "LATE_DELIVERY".equals(topic) ? List.of(CALLBACK) : List.of();
  }

  /** The case of the order that isn't closed, if there is one. */
  @Transactional(readOnly = true)
  public java.util.Optional<String> openCaseOf(String orderId) {
    return cases.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
        .filter(c -> !SupportCaseEntity.CLOSED.equals(c.getStatus())).map(SupportCaseEntity::getCaseId).findFirst();
  }

  /**
   * Opens a case for an order.
   *
   * @throws SupportConflictException if the order already has a case that isn't closed
   */
  @Transactional
  public SupportCaseEntity open(String orderId, String topic, String description) {
    OrderEntity order = orders.getForUpdate(orderId); // 404 if unknown; serializes concurrent requests
    for (SupportCaseEntity earlier : cases.findByOrderIdOrderByCreatedAtDesc(orderId)) {
      if (!SupportCaseEntity.CLOSED.equals(earlier.getStatus())) {
        throw new SupportConflictException("Order " + orderId + " already has open support case "
            + earlier.getCaseId() + ".");
      }
    }
    String caseId = "CASE-" + shortId();
    SupportCaseEntity created = cases.save(
        new SupportCaseEntity(caseId, orderId, order.getCustomerEmail(), topic, description));
    for (String kind : initialSteps(topic)) {
      actions.save(new SupportActionEntity("ACT-" + shortId(), caseId, orderId, kind, null,
          "Started with the case (" + topic + ")"));
    }
    LOG.info("[support] {} opened for order {} (topic {}, starts with {})", caseId, orderId, topic,
        initialSteps(topic));
    return created;
  }

  @Transactional
  public void attachProcess(String caseId, long processInstanceKey) {
    SupportCaseEntity c = getForUpdate(caseId);
    if (c.getProcessInstanceKey() == null) {
      c.setProcessInstanceKey(processInstanceKey);
    }
  }

  /**
   * Records a step the agent starts, after checking the rules. The caller then activates the
   * matching activity in the ad-hoc sub-process, passing the action id along.
   *
   * @throws SupportConflictException if the case isn't open or the rules don't allow the step
   */
  @Transactional
  public SupportActionEntity request(String caseId, String kind, BigDecimal amount, String note) {
    SupportCaseEntity c = getForUpdate(caseId);
    if (!SupportCaseEntity.OPEN.equals(c.getStatus())) {
      throw new SupportConflictException("Case " + caseId + " is " + c.getStatus() + ": no more steps can be started.");
    }
    BigDecimal value = amount == null ? null : amount.setScale(2, RoundingMode.HALF_UP);
    Limits limits = limits(c, true);
    switch (kind) {
      case REFUND -> {
        requireAmount(value, kind);
        if (value.compareTo(limits.refundable()) > 0) {
          throw new SupportConflictException(refundRefusal(c.getOrderId(), limits.refundable()));
        }
      }
      case GIFT_CARD -> {
        requireAmount(value, kind);
        if (value.compareTo(limits.giftCardLeft()) > 0) {
          throw new SupportConflictException("Goodwill gift cards add up to at most " + GIFT_CARD_LIMIT
              + " EUR per case; " + limits.giftCardLeft() + " EUR is left.");
        }
      }
      case REPLACEMENT -> {
        if (!limits.canReplace()) {
          throw new SupportConflictException("Order " + c.getOrderId()
              + " hasn't shipped, so there is nothing to replace yet.");
        }
      }
      case CALLBACK -> {
        if (limits.callOpen()) {
          throw new SupportConflictException("A call back is already waiting in case " + caseId + ".");
        }
      }
      case CLOSE -> {
        if (note == null || note.isBlank()) {
          throw new SupportConflictException("Say how the case was resolved before closing it.");
        }
        c.setStatus(SupportCaseEntity.CLOSING);
      }
      default -> throw new SupportConflictException("Unknown step " + kind + ".");
    }
    SupportActionEntity action = actions.save(new SupportActionEntity("ACT-" + shortId(), caseId,
        c.getOrderId(), kind, kind.equals(REFUND) || kind.equals(GIFT_CARD) ? value : null, note));
    LOG.info("[support] {} {} requested ({}): {}", caseId, kind, action.getActionId(), value == null ? "" : value);
    return action;
  }

  /** The activity couldn't be activated in Camunda: the step never ran. */
  @Transactional
  public void abandon(String actionId, String reason) {
    SupportCaseEntity c = lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      a.finish(SupportActionEntity.CANCELLED, reason);
      if (CLOSE.equals(a.getKind()) && SupportCaseEntity.CLOSING.equals(c.getStatus())) {
        c.setStatus(SupportCaseEntity.OPEN);
      }
    }
  }

  // ---------- Job workers (each one idempotent per action) ----------

  /** "Refund customer": refunds the amount the agent chose, if the order still allows it. */
  @Transactional
  public SupportActionEntity refund(String actionId) {
    SupportCaseEntity c = lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      BigDecimal left = limits(c, false).refundable();
      if (a.getAmount().compareTo(left) > 0) {
        a.finish(SupportActionEntity.REFUSED, "Only " + left + " EUR could still be refunded");
      } else {
        // In a real app: the payment provider's refund API, with the action id as idempotency key
        a.finish(SupportActionEntity.DONE, "RF-" + shortId());
      }
      LOG.info("[support] {} refund {} EUR: {} {}", c.getCaseId(), a.getAmount(), a.getStatus(), a.getResult());
    }
    return a;
  }

  /** "Send replacement": in a real app, an order to the warehouse. */
  @Transactional
  public SupportActionEntity sendReplacement(String actionId) {
    SupportCaseEntity c = lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      if (limits(c, false).canReplace()) {
        a.finish(SupportActionEntity.DONE, "RS-" + shortId());
      } else {
        a.finish(SupportActionEntity.REFUSED, "The order hasn't shipped");
      }
      LOG.info("[support] {} replacement: {} {}", c.getCaseId(), a.getStatus(), a.getResult());
    }
    return a;
  }

  /** "Send goodwill gift card": issues a gift card to the customer. */
  @Transactional
  public SupportActionEntity sendGiftCard(String actionId) {
    SupportCaseEntity c = lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      BigDecimal left = limits(c, false).giftCardLeft();
      if (a.getAmount().compareTo(left) > 0) {
        a.finish(SupportActionEntity.REFUSED, "Only " + left + " EUR of goodwill was left in this case");
      } else {
        a.finish(SupportActionEntity.DONE,
            giftCards.issue(a.getAmount().doubleValue(), c.getCustomerEmail()).getCode());
      }
      LOG.info("[support] {} gift card {} EUR: {} {}", c.getCaseId(), a.getAmount(), a.getStatus(), a.getResult());
    }
    return a;
  }

  /**
   * "Close case": records the resolution. Steps still waiting (such as a call back nobody made)
   * are marked cancelled: completing this activity fulfils the ad-hoc sub-process's completion
   * condition, and Camunda then cancels the activities that are still active.
   */
  @Transactional
  public SupportCaseEntity close(String actionId) {
    SupportCaseEntity c = lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      a.finish(SupportActionEntity.DONE, a.getNote());
      for (SupportActionEntity other : actions.findByCaseIdOrderByCreatedAtAsc(c.getCaseId())) {
        if (other.isRequested()) {
          other.finish(SupportActionEntity.CANCELLED, "Still open when the case was closed");
        }
      }
      c.setStatus(SupportCaseEntity.CLOSED);
      c.setResolution(a.getNote());
      c.setClosedAt(Instant.now());
      LOG.info("[support] {} closed: {}", c.getCaseId(), a.getNote());
    }
    return c;
  }

  /**
   * The agent called the customer (completes the "Call the customer" user task).
   *
   * @throws SupportConflictException if no call back is waiting
   */
  @Transactional
  public SupportActionEntity requireOpenCall(String caseId) {
    SupportCaseEntity c = getForUpdate(caseId);
    return actions.findByCaseIdOrderByCreatedAtAsc(c.getCaseId()).stream()
        .filter(a -> CALLBACK.equals(a.getKind()) && a.isRequested())
        .findFirst()
        .orElseThrow(() -> new SupportConflictException("No call back is waiting in case " + caseId + "."));
  }

  @Transactional
  public void recordCall(String actionId, String note) {
    lockCaseOf(actionId);
    SupportActionEntity a = action(actionId);
    if (a.isRequested()) {
      a.finish(SupportActionEntity.DONE, note);
    }
  }

  @Transactional
  public void recordNotification(String caseId, String template) {
    getForUpdate(caseId).setLastNotification(template);
  }

  // ---------- Reads ----------

  @Transactional(readOnly = true)
  public SupportCaseEntity get(String caseId) {
    return cases.findById(caseId).orElseThrow(() -> new SupportCaseNotFoundException(caseId));
  }

  @Transactional(readOnly = true)
  public List<SupportCaseEntity> latest(int limit) {
    return cases.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit));
  }

  @Transactional(readOnly = true)
  public List<SupportActionEntity> actions(String caseId) {
    return actions.findByCaseIdOrderByCreatedAtAsc(caseId);
  }

  @Transactional(readOnly = true)
  public Limits limits(String caseId) {
    return limits(get(caseId), true);
  }

  /**
   * What can still be done in a case. countRequested: also count steps that were started but
   * haven't run yet (when deciding whether to accept a new request), or only those that ran
   * (when the worker carries one of them out).
   */
  private Limits limits(SupportCaseEntity c, boolean countRequested) {
    OrderEntity order = orders.get(c.getOrderId());
    List<SupportActionEntity> mine = actions.findByCaseIdOrderByCreatedAtAsc(c.getCaseId());
    BigDecimal pendingRefunds = BigDecimal.ZERO;
    BigDecimal giftCardsUsed = BigDecimal.ZERO;
    boolean callOpen = false;
    for (SupportActionEntity a : mine) {
      boolean counts = SupportActionEntity.DONE.equals(a.getStatus()) || (countRequested && a.isRequested());
      if (REFUND.equals(a.getKind()) && countRequested && a.isRequested()) {
        pendingRefunds = pendingRefunds.add(a.getAmount());
      }
      if (GIFT_CARD.equals(a.getKind()) && counts) {
        giftCardsUsed = giftCardsUsed.add(a.getAmount());
      }
      callOpen |= CALLBACK.equals(a.getKind()) && a.isRequested();
    }
    BigDecimal refundable = refundable(PAID.contains(order.getStatus()), order.getAmountToPay(),
        returnRefund(order.getOrderId()), actions.refundedForOrder(order.getOrderId()).add(pendingRefunds));
    return new Limits(refundable, GIFT_CARD_LIMIT.subtract(giftCardsUsed).max(BigDecimal.ZERO),
        SHIPPED.contains(order.getStatus()), callOpen);
  }

  /** What may still be refunded of an order: what was paid, less a return's refund and earlier support refunds. */
  public static BigDecimal refundable(boolean paid, BigDecimal amountPaid, BigDecimal returnRefund,
      BigDecimal supportRefunds) {
    if (!paid || amountPaid == null) {
      return BigDecimal.ZERO.setScale(2);
    }
    return amountPaid.subtract(returnRefund).subtract(supportRefunds).max(BigDecimal.ZERO)
        .setScale(2, RoundingMode.HALF_UP);
  }

  private BigDecimal returnRefund(String orderId) {
    return returns.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
        .filter(r -> r.getStatus() == ReturnStatus.REFUNDED && r.getRefundAmount() != null)
        .map(ReturnEntity::getRefundAmount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  private String refundRefusal(String orderId, BigDecimal refundable) {
    if (refundable.signum() > 0) {
      return "At most " + refundable + " EUR of order " + orderId + " can still be refunded.";
    }
    OrderEntity order = orders.get(orderId);
    return PAID.contains(order.getStatus())
        ? "Order " + orderId + " was refunded in full already (by a return or earlier support refunds)."
        : "Order " + orderId + " can't be refunded: it is " + order.getStatus() + ", so the customer hasn't paid"
            + (order.getRefundId() != null ? " (or got the money back when it was cancelled)." : ".");
  }

  private static void requireAmount(BigDecimal amount, String kind) {
    if (amount == null || amount.signum() <= 0) {
      throw new SupportConflictException("A " + kind.toLowerCase().replace('_', ' ') + " needs an amount above 0.");
    }
  }

  /**
   * Locks the case a step belongs to. Every write to a step locks its case first, and the step
   * is loaded only after that, so a retried job or a parallel step never works on a stale status.
   */
  private SupportCaseEntity lockCaseOf(String actionId) {
    String caseId = actions.caseIdOf(actionId)
        .orElseThrow(() -> new SupportConflictException("Support step " + actionId + " does not exist."));
    return getForUpdate(caseId);
  }

  private SupportActionEntity action(String actionId) {
    return actions.findById(actionId)
        .orElseThrow(() -> new SupportConflictException("Support step " + actionId + " does not exist."));
  }

  private SupportCaseEntity getForUpdate(String caseId) {
    return cases.findForUpdate(caseId).orElseThrow(() -> new SupportCaseNotFoundException(caseId));
  }

  private static String shortId() {
    return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
  }
}
