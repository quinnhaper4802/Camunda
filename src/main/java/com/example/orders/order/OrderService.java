package com.example.orders.order;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * All reads and writes of the order database. Every write is idempotent, because Camunda
 * delivers each job at least once: a retried job must not create duplicates or charge twice.
 */
@Service
public class OrderService {

  private static final Logger LOG = LoggerFactory.getLogger(OrderService.class);

  private final OrderRepository repository;

  public OrderService(OrderRepository repository) {
    this.repository = repository;
  }

  /**
   * Creates the order if it doesn't exist yet, otherwise only fills in the process instance key.
   *
   * <p>POST /orders and the "register-order" job both call this for the same order at about the
   * same moment. The row lock makes the second caller wait and then see the key already set, so
   * it changes nothing instead of failing on the version check.
   */
  @Transactional
  public OrderEntity register(String orderId, Long processInstanceKey, String source,
      String customerEmail, String customerTier, Double amount) {
    OrderEntity order = repository.findForUpdate(orderId).orElseGet(() -> repository.save(
        new OrderEntity(orderId, source, customerEmail, customerTier, money(amount))));
    if (processInstanceKey != null && order.getProcessInstanceKey() == null) {
      order.setProcessInstanceKey(processInstanceKey);
    }
    return order;
  }

  @Transactional(readOnly = true)
  public OrderEntity get(String orderId) {
    return repository.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
  }

  /**
   * Reads the order and locks its row until the caller's transaction ends. Used when opening a
   * return, so two requests at the same time can't both open one.
   */
  @Transactional
  public OrderEntity getForUpdate(String orderId) {
    return repository.findForUpdate(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
  }

  @Transactional(readOnly = true)
  public List<OrderEntity> latest(int limit) {
    return repository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit));
  }

  /** Orders whose id starts with the prefix, oldest first (e.g. the orders of one subscription). */
  @Transactional(readOnly = true)
  public List<OrderEntity> ordersStartingWith(String prefix) {
    return repository.findByOrderIdStartingWithOrderByCreatedAtAsc(prefix);
  }

  /** Counts and revenue over all orders, computed by the database. */
  @Transactional(readOnly = true)
  public OrderStats stats() {
    java.util.Map<OrderStatus, Long> byStatus = new java.util.EnumMap<>(OrderStatus.class);
    long total = 0, running = 0, completed = 0, failed = 0;
    BigDecimal revenue = BigDecimal.ZERO;
    for (Object[] row : repository.countAndSumByStatus()) {
      OrderStatus status = (OrderStatus) row[0];
      long count = ((Number) row[1]).longValue();
      byStatus.put(status, count);
      total += count;
      if (status == OrderStatus.COMPLETED) {
        completed += count;
        revenue = revenue.add(row[2] == null ? BigDecimal.ZERO : new BigDecimal(row[2].toString()));
      } else if (status.isFinal()) {
        failed += count;
      } else {
        running += count;
      }
    }
    return new OrderStats(total, running, completed, failed, revenue.setScale(2, java.math.RoundingMode.HALF_UP), byStatus);
  }

  /** The payment of an earlier attempt, if any (idempotency key = orderId). */
  @Transactional(readOnly = true)
  public Optional<String> existingTransaction(String orderId) {
    return repository.findById(orderId).map(OrderEntity::getTransactionId);
  }

  /** "Pay with gift card" ran: what the card paid; with nothing left to charge, the order is paid. */
  @Transactional
  public void recordGiftCard(String orderId, String giftCardCode, BigDecimal giftCardAmount, boolean fullyPaid) {
    update(orderId, order -> {
      order.setGiftCard(giftCardAmount.signum() > 0 ? giftCardCode : null, giftCardAmount);
      if (fullyPaid && order.getStatus() == OrderStatus.RECEIVED) {
        order.setStatus(OrderStatus.PAID);
      }
    });
  }

  /** The refund of an earlier attempt, if any. */
  @Transactional(readOnly = true)
  public Optional<String> existingRefund(String orderId) {
    return repository.findById(orderId).map(OrderEntity::getRefundId);
  }

  @Transactional
  public void recordPayment(String orderId, String transactionId) {
    update(orderId, order -> {
      order.setTransactionId(transactionId);
      order.setStatus(OrderStatus.PAID);
    });
  }

  @Transactional
  public void recordRefund(String orderId, String refundId) {
    update(orderId, order -> order.setRefundId(refundId));
  }

  /**
   * Stores the result of the "Price order" step. Only the first call counts: the order must be
   * locked by the caller (getForUpdate) and a retried job must not price it again.
   */
  @Transactional
  public void recordPricing(String orderId, BigDecimal discount, BigDecimal total, String promoCode,
      String promoCodeStatus, String promotions) {
    OrderEntity order = getForUpdate(orderId);
    if (order.getTotal() == null) {
      order.setPricing(discount, total, promoCode, promoCodeStatus, promotions);
    }
  }

  /**
   * "Ship order" hands the parcel to the carrier. The row lock orders it against
   * {@link #changeAddress}: an address change either comes first (and ships) or sees the tracking
   * number and is refused, never half of each.
   */
  @Transactional
  public OrderEntity recordShippingRequest(String orderId, String country, boolean express) {
    OrderEntity order = getForUpdate(orderId);
    order.setShippingRequest(country, express);
    return order;
  }

  /** What the "Choose carrier" decision picked. Same values on a retried job, so it can run twice. */
  @Transactional
  public void recordCarrier(String orderId, String carrier, String service, BigDecimal cost, Integer days) {
    repository.findForUpdate(orderId).ifPresent(order -> order.setCarrier(carrier, service, cost, days));
  }

  @Transactional
  public void recordShipment(String orderId, String trackingNumber) {
    repository.findForUpdate(orderId).ifPresentOrElse(order -> {
      order.setTrackingNumber(trackingNumber);
      if (order.getShippedTo() == null) {
        order.setShippedTo(order.getShippingAddress());
      }
      if (!order.getStatus().isFinal()) {
        order.setStatus(OrderStatus.SHIPPED);
      }
    }, () -> LOG.warn("Order {} is not in the database (started before it existed?); skipping update", orderId));
  }

  /** The address given with the order. Only set once, so a retried job can't undo a later change. */
  @Transactional
  public void recordShippingAddress(String orderId, String address) {
    String clean = cleanAddress(address);
    if (clean == null) {
      return;
    }
    repository.findForUpdate(orderId).ifPresent(order -> {
      if (order.getShippingAddress() == null) {
        order.setShippingAddress(clean);
      }
    });
  }

  /** What happened to an address change: applied (with the address now used) or refused (why). */
  public record AddressChange(boolean applied, String address, String reason) {}

  /** Why the address can't be changed any more, or null if it still can. */
  public static String addressChangeRefusal(OrderEntity order) {
    if (order.getStatus().isFinal()) {
      return "Order " + order.getOrderId() + " is already " + order.getStatus();
    }
    if (order.getTrackingNumber() != null) {
      return "The parcel is already with the carrier (tracking " + order.getTrackingNumber() + ")";
    }
    return null;
  }

  /**
   * "Change delivery address": applies the change unless the parcel was already handed to the
   * carrier (or the order ended). Locks the row, see {@link #recordShipment}.
   */
  @Transactional
  public AddressChange changeAddress(String orderId, String newAddress) {
    String clean = cleanAddress(newAddress);
    OrderEntity order = repository.findForUpdate(orderId).orElse(null);
    if (order == null) {
      return new AddressChange(false, null, "Order " + orderId + " is not in the database");
    }
    String refusal = clean == null ? "No address given" : addressChangeRefusal(order);
    if (refusal != null) {
      order.setAddressChangeNote("Refused: " + refusal);
      return new AddressChange(false, order.getShippingAddress(), refusal);
    }
    if (!clean.equals(order.getShippingAddress())) {
      order.setShippingAddress(clean);
      order.addAddressChange();
    }
    order.setAddressChangeNote("Changed " + java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
    return new AddressChange(true, clean, null);
  }

  static String cleanAddress(String address) {
    if (address == null) {
      return null;
    }
    String clean = address.strip().replaceAll("\\s*\\R\\s*", ", ").replaceAll("\\s{2,}", " ");
    return clean.isEmpty() ? null : clean.length() > 300 ? clean.substring(0, 300) : clean;
  }

  /**
   * The order waits for these SKUs. The deadline is set the first time only, so an order that
   * waits again (the restock was not enough) still gives up at the original time.
   *
   * @return the deadline
   */
  @Transactional
  public Instant recordBackorder(String orderId, Collection<String> skus, Duration maxWait) {
    Instant deadline = Instant.now().plus(maxWait).truncatedTo(ChronoUnit.SECONDS);
    OrderEntity order = repository.findForUpdate(orderId).orElse(null);
    if (order == null) {
      LOG.warn("Order {} is not in the database; back-order not recorded", orderId);
      return deadline;
    }
    order.setBackorder(skus.stream().distinct().toList());
    if (order.getBackorderUntil() == null) {
      order.setBackorderUntil(deadline);
    }
    return order.getBackorderUntil();
  }

  /** The stock arrived: the order no longer waits (it reserves again next). */
  @Transactional
  public void clearBackorder(String orderId) {
    update(orderId, order -> order.setBackorder(null));
  }

  /**
   * A fraud check finished. Checks of one order run in parallel, so the row is locked while the
   * result is added (otherwise two checks finishing together could overwrite each other).
   */
  @Transactional
  public void recordFraudCheck(String orderId, FraudCheck result) {
    repository.findForUpdate(orderId).ifPresentOrElse(order -> order.putFraudCheck(result),
        () -> LOG.warn("Order {} is not in the database; fraud check not recorded", orderId));
  }

  /** How many other orders this e-mail address placed since the given time. */
  @Transactional(readOnly = true)
  public long countRecentOrders(String email, Instant since, String exceptOrderId) {
    return repository.countByCustomerEmailIgnoreCaseAndCreatedAtAfterAndOrderIdNot(email, since, exceptOrderId);
  }

  /** How many other e-mail addresses already paid with this gift card. */
  @Transactional(readOnly = true)
  public long countOtherGiftCardCustomers(String giftCardCode, String email) {
    return repository.countOtherGiftCardCustomers(giftCardCode, email);
  }

  /**
   * "Approve order" was opened for this group, due at dueAt, with this many rounds. A second round
   * keeps the first round's due date and group.
   *
   * @return the due date that applies (the first round's)
   */
  @Transactional
  public Instant recordApprovalOpened(String orderId, Instant dueAt, String group, int rounds) {
    Instant due = dueAt.truncatedTo(ChronoUnit.SECONDS);
    OrderEntity order = repository.findForUpdate(orderId).orElse(null);
    if (order == null) {
      LOG.warn("Order {} is not in the database; approval not recorded", orderId);
      return due;
    }
    order.setApproval(due, group);
    order.setApprovalsNeeded(rounds);
    return order.getApprovalDueAt();
  }

  /**
   * Four-eyes rule: who may decide this round. Records the decider and returns null, or returns
   * why not (the person already decided another round of this order).
   */
  @Transactional
  public String claimApprovalRound(String orderId, int round, String decider) {
    OrderEntity order = repository.findForUpdate(orderId).orElse(null);
    if (order == null) {
      return null;
    }
    for (var earlier : order.getApprovalDecidedBy().entrySet()) {
      if (earlier.getKey() != round && earlier.getValue().equalsIgnoreCase(decider)) {
        return "%s already decided round %d of this order; a second person must decide round %d (four-eyes rule)"
            .formatted(earlier.getValue(), earlier.getKey(), round);
      }
    }
    order.putApprovalDecider(round, decider);
    return null;
  }

  /**
   * A reminder went out.
   *
   * @return the group that was reminded (null if the order is not in the database)
   */
  @Transactional
  public String recordApprovalReminder(String orderId) {
    OrderEntity order = repository.findForUpdate(orderId).orElse(null);
    if (order == null) {
      LOG.warn("Order {} is not in the database; reminder not recorded", orderId);
      return null;
    }
    order.addApprovalReminder();
    return order.getApprovalGroup();
  }

  /** The approval was handed over to another group. */
  @Transactional
  public void recordApprovalEscalated(String orderId, String group) {
    update(orderId, order -> order.setApprovalEscalated(group, Instant.now().truncatedTo(ChronoUnit.SECONDS)));
  }

  /** Running orders that wait for this SKU. */
  @Transactional(readOnly = true)
  public List<String> waitingFor(String sku) {
    return repository.findOrderIdsWaitingFor(sku,
        Arrays.stream(OrderStatus.values()).filter(OrderStatus::isFinal).toList());
  }

  /** A product recall stopped this order (keeps the first SKU if two recalls hit it). */
  @Transactional
  public void recordRecall(String orderId, String sku) {
    update(orderId, order -> {
      if (order.getRecalledSku() == null) {
        order.setRecalledSku(sku);
      }
    });
  }

  /** Orders a recall of this SKU stopped while they were running. */
  @Transactional(readOnly = true)
  public List<String> stoppedByRecall(String sku) {
    return repository.findOrderIdsStoppedByRecall(sku);
  }

  @Transactional
  public void recordNotification(String orderId, String template, Double amountUsd) {
    update(orderId, order -> {
      order.setLastNotification(template);
      if (amountUsd != null) {
        order.setAmountUsd(money(amountUsd));
      }
      OrderStatus newStatus = OrderStatus.fromNotificationTemplate(template);
      if (newStatus != null) {
        order.setStatus(newStatus);
        if (newStatus.isFinal()) {
          order.setBackorder(null); // cancelled while waiting, or gave up
        }
        if (newStatus == OrderStatus.COMPLETED && order.getCompletedAt() == null) {
          order.setCompletedAt(java.time.Instant.now());
        }
      }
    });
  }

  private void update(String orderId, Consumer<OrderEntity> change) {
    repository.findById(orderId).ifPresentOrElse(change,
        () -> LOG.warn("Order {} is not in the database (started before it existed?); skipping update", orderId));
  }

  private static BigDecimal money(Double value) {
    return value == null ? BigDecimal.ZERO : BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP);
  }
}
