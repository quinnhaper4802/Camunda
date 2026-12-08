package com.example.orders.subscriptions;

import com.example.orders.model.OrderItem;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Subscriptions. The API creates them and records customer requests; subscription-process does
 * the rest through the job workers. Every worker method is idempotent (a job can run twice), and
 * every write locks the subscription row, because the API and the workers write at the same time.
 */
@Service
public class SubscriptionService {

  private static final Logger LOG = LoggerFactory.getLogger(SubscriptionService.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<List<OrderItem>> ITEMS = new TypeReference<>() {};

  /** Shortest interval accepted (short ones are handy for trying it out). */
  public static final Duration MIN_INTERVAL = Duration.ofSeconds(30);
  public static final Duration MAX_INTERVAL = Duration.ofDays(366);

  private final SubscriptionRepository repository;
  private final OrderService orders;

  public SubscriptionService(SubscriptionRepository repository, OrderService orders) {
    this.repository = repository;
    this.orders = orders;
  }

  /** A subscription as shown in the API and dashboard. */
  public record SubscriptionView(String subscriptionId, String customerEmail, String customerTier,
      List<OrderItem> items, BigDecimal amount, String paymentMethod, String interval,
      Integer maxDeliveries, String status, String pendingAction, Instant nextDeliveryAt,
      int ordersPlaced, int ordersDelivered, int consecutiveFailures, Long processInstanceKey,
      Instant createdAt, Instant endedAt, List<SubscriptionOrder> orders) {}

  /** One order the subscription placed. */
  public record SubscriptionOrder(String orderId, OrderStatus status, BigDecimal total, Instant createdAt) {}

  /** What "Record order result" decided: CONTINUE, DONE or STOPPED, and the next date. */
  public record Decision(String next, Instant nextDeliveryAt, int ordersPlaced, int ordersDelivered) {}

  /**
   * Parses an ISO-8601 duration such as P7D or PT2M.
   *
   * @throws InvalidIntervalException if it isn't one, or it's shorter than 30 seconds or longer than a year
   */
  public static Duration parseInterval(String text) {
    Duration interval;
    try {
      interval = Duration.parse(text.trim().toUpperCase(java.util.Locale.ROOT));
    } catch (DateTimeParseException | NullPointerException e) {
      throw new InvalidIntervalException("must be an ISO-8601 duration such as P7D (weekly) or PT2M (every 2 minutes)");
    }
    if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
      throw new InvalidIntervalException("must be between 30 seconds (PT30S) and 366 days (P366D)");
    }
    return interval;
  }

  @Transactional
  public SubscriptionEntity create(String customerEmail, String customerTier, List<OrderItem> items,
      double amount, String paymentMethod, String interval, Integer maxDeliveries) {
    Duration parsed = parseInterval(interval);
    String id = "SUB-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    SubscriptionEntity s = repository.save(new SubscriptionEntity(id, customerEmail,
        customerTier == null ? "STANDARD" : customerTier, toJson(items),
        BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP),
        paymentMethod == null || paymentMethod.isBlank() ? "VISA" : paymentMethod, parsed.toString(),
        maxDeliveries));
    LOG.info("[subscriptions] {} created for {} every {} ({} deliveries)", id, customerEmail, parsed,
        maxDeliveries == null ? "until cancelled" : maxDeliveries);
    return s;
  }

  /** Starting the process failed: forget the subscription. */
  @Transactional
  public void abort(String subscriptionId) {
    repository.findById(subscriptionId).ifPresent(repository::delete);
  }

  @Transactional
  public void attachProcess(String subscriptionId, long processInstanceKey) {
    SubscriptionEntity s = lock(subscriptionId);
    if (s.getProcessInstanceKey() == null) {
      s.setProcessInstanceKey(processInstanceKey);
    }
  }

  @Transactional(readOnly = true)
  public SubscriptionEntity get(String subscriptionId) {
    return repository.findById(subscriptionId).orElseThrow(() -> new SubscriptionNotFoundException(subscriptionId));
  }

  public List<OrderItem> items(SubscriptionEntity s) {
    try {
      return JSON.readValue(s.getItemsJson(), ITEMS);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Stored items of " + s.getSubscriptionId() + " can't be read", e);
    }
  }

  // ---------- Customer requests (API) ----------

  /**
   * Records a customer request before the API sends it to the process as a message. Only one
   * request can wait at a time, so a double click can't pause twice or skip two deliveries.
   *
   * @throws SubscriptionConflictException if the action doesn't fit the status, or another request waits
   */
  @Transactional
  public SubscriptionEntity requestAction(String subscriptionId, String action) {
    SubscriptionEntity s = lock(subscriptionId);
    boolean allowed = switch (action) {
      case SubscriptionStatus.SKIP, SubscriptionStatus.PAUSE -> SubscriptionStatus.ACTIVE.equals(s.getStatus());
      case SubscriptionStatus.RESUME -> SubscriptionStatus.PAUSED.equals(s.getStatus());
      case SubscriptionStatus.CANCEL -> !SubscriptionStatus.FINAL.contains(s.getStatus());
      default -> false;
    };
    if (!allowed) {
      throw new SubscriptionConflictException("Cannot " + action.toLowerCase() + " subscription "
          + subscriptionId + ": it is " + s.getStatus() + ".");
    }
    if (s.getPendingAction() != null) {
      throw new SubscriptionConflictException("Subscription " + subscriptionId + " is still working on the "
          + "earlier request (" + s.getPendingAction() + "). Try again in a moment.");
    }
    s.setPendingAction(action);
    return s;
  }

  /** Sending the message failed: allow the request again. */
  @Transactional
  public void clearAction(String subscriptionId, String action) {
    SubscriptionEntity s = lock(subscriptionId);
    if (action.equals(s.getPendingAction())) {
      s.setPendingAction(null);
    }
  }

  // ---------- Process steps (workers) ----------

  /** "Prepare order": the id of this cycle's order (the same one again for a retried job). */
  @Transactional
  public String prepareOrder(String subscriptionId) {
    SubscriptionEntity s = lock(subscriptionId);
    if (s.getPendingOrderId() == null) {
      s.setOrdersPlaced(s.getOrdersPlaced() + 1);
      s.setPendingOrderId(subscriptionId + "-" + s.getOrdersPlaced());
    }
    return s.getPendingOrderId();
  }

  /**
   * "Record order result, plan next delivery": counts the order that just ended, works out the
   * next delivery date on the original schedule, and decides whether to go on.
   */
  @Transactional
  public Decision recordOrder(String subscriptionId) {
    SubscriptionEntity s = lock(subscriptionId);
    if (s.getPendingOrderId() != null) { // a retried job finds it already recorded
      OrderStatus result = orders.get(s.getPendingOrderId()).getStatus();
      if (result == OrderStatus.COMPLETED) {
        s.setOrdersDelivered(s.getOrdersDelivered() + 1);
        s.setConsecutiveFailures(0);
      } else {
        s.setConsecutiveFailures(s.getConsecutiveFailures() + 1);
      }
      s.setLastOrderId(s.getPendingOrderId());
      s.setPendingOrderId(null);
      s.setNextDeliveryAt(nextAfter(s.getNextDeliveryAt(), Duration.parse(s.getInterval()), Instant.now()));
      LOG.info("[subscriptions] {} order {} ended {}; next delivery {}", subscriptionId, s.getLastOrderId(),
          result, s.getNextDeliveryAt());
    }
    return new Decision(decide(s), s.getNextDeliveryAt(), s.getOrdersPlaced(), s.getOrdersDelivered());
  }

  /** The first date on the schedule (previous + n × interval) that is still in the future. */
  static Instant nextAfter(Instant previous, Duration interval, Instant now) {
    Instant next = previous.plus(interval);
    while (!next.isAfter(now)) { // an order that took longer than the interval: skip missed slots
      next = next.plus(interval);
    }
    return next;
  }

  private static String decide(SubscriptionEntity s) {
    if (s.getConsecutiveFailures() >= SubscriptionStatus.MAX_CONSECUTIVE_FAILURES) {
      return SubscriptionStatus.NEXT_STOPPED;
    }
    if (s.getMaxDeliveries() != null && s.getOrdersPlaced() >= s.getMaxDeliveries()) {
      return SubscriptionStatus.NEXT_DONE;
    }
    return SubscriptionStatus.NEXT_CONTINUE;
  }

  /** "Move next delivery one interval later": applies the waiting SKIP request once. */
  @Transactional
  public Instant skip(String subscriptionId) {
    SubscriptionEntity s = lock(subscriptionId);
    if (SubscriptionStatus.SKIP.equals(s.getPendingAction())) {
      s.setNextDeliveryAt(s.getNextDeliveryAt().plus(Duration.parse(s.getInterval())));
      s.setPendingAction(null);
      LOG.info("[subscriptions] {} skipped a delivery; next {}", subscriptionId, s.getNextDeliveryAt());
    }
    return s.getNextDeliveryAt();
  }

  /** "Pause subscription". */
  @Transactional
  public void pause(String subscriptionId) {
    SubscriptionEntity s = lock(subscriptionId);
    if (SubscriptionStatus.ACTIVE.equals(s.getStatus())) {
      s.setStatus(SubscriptionStatus.PAUSED);
    }
    if (SubscriptionStatus.PAUSE.equals(s.getPendingAction())) {
      s.setPendingAction(null);
    }
  }

  /** "Resume subscription": the next order comes one interval after resuming. */
  @Transactional
  public Instant resume(String subscriptionId) {
    SubscriptionEntity s = lock(subscriptionId);
    if (SubscriptionStatus.PAUSED.equals(s.getStatus())) {
      s.setStatus(SubscriptionStatus.ACTIVE);
      s.setNextDeliveryAt(Instant.now().plus(Duration.parse(s.getInterval())));
    }
    if (SubscriptionStatus.RESUME.equals(s.getPendingAction())) {
      s.setPendingAction(null);
    }
    return s.getNextDeliveryAt();
  }

  /** A "notify-subscription" task ran: the template says which final status the subscription has. */
  @Transactional
  public SubscriptionEntity recordNotification(String subscriptionId, String template) {
    SubscriptionEntity s = lock(subscriptionId);
    String status = SubscriptionStatus.fromNotificationTemplate(template);
    if (status != null && !SubscriptionStatus.FINAL.contains(s.getStatus())) {
      s.setStatus(status);
      s.setEndedAt(Instant.now());
      s.setPendingAction(null);
    }
    return s;
  }

  // ---------- Reads ----------

  @Transactional(readOnly = true)
  public List<SubscriptionView> subscriptions() {
    return repository.findAllByOrderByCreatedAtDesc().stream().map(this::view).toList();
  }

  @Transactional(readOnly = true)
  public SubscriptionView subscription(String subscriptionId) {
    return view(get(subscriptionId));
  }

  private SubscriptionView view(SubscriptionEntity s) {
    List<SubscriptionOrder> placed = orders.ordersStartingWith(s.getSubscriptionId() + "-").stream()
        .map(o -> new SubscriptionOrder(o.getOrderId(), o.getStatus(), o.getAmountToPay(), o.getCreatedAt()))
        .toList();
    boolean waiting = SubscriptionStatus.ACTIVE.equals(s.getStatus());
    return new SubscriptionView(s.getSubscriptionId(), s.getCustomerEmail(), s.getCustomerTier(), items(s),
        s.getAmount(), s.getPaymentMethod(), s.getInterval(), s.getMaxDeliveries(), s.getStatus(),
        s.getPendingAction(), waiting ? s.getNextDeliveryAt() : null, s.getOrdersPlaced(),
        s.getOrdersDelivered(), s.getConsecutiveFailures(), s.getProcessInstanceKey(), s.getCreatedAt(),
        s.getEndedAt(), placed);
  }

  private SubscriptionEntity lock(String subscriptionId) {
    return repository.findForUpdate(subscriptionId).orElseThrow(() -> new SubscriptionNotFoundException(subscriptionId));
  }

  private static String toJson(List<OrderItem> items) {
    try {
      return JSON.writeValueAsString(items);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException(e);
    }
  }
}
