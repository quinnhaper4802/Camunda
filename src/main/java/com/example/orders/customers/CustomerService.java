package com.example.orders.customers;

import com.example.orders.giftcards.GiftCardRepository;
import com.example.orders.notifications.NotificationRepository;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import com.example.orders.process.ProcessStatus;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnRepository;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionRepository;
import com.example.orders.subscriptions.SubscriptionStatus;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Everything the app knows about one customer, for whoever has them on the phone: what they ordered and
 * paid, where their running orders are right now (live from Camunda), open returns, cases and
 * subscriptions, and one history of it all with the messages they got. A customer is an e-mail address,
 * in any case; there is no customer table.
 */
@Service
public class CustomerService {

  /** Running orders whose step is looked up in Camunda; more are counted. */
  static final int LIVE_ORDERS = 10;
  static final int RECENT = 50;
  static final int HISTORY = 80;
  private static final List<OrderStatus> FINISHED =
      Arrays.stream(OrderStatus.values()).filter(OrderStatus::isFinal).toList();

  private final OrderRepository orders;
  private final ReturnRepository returns;
  private final SupportCaseRepository cases;
  private final SubscriptionRepository subscriptions;
  private final NotificationRepository messages;
  private final GiftCardRepository giftCards;
  private final OrderProcessService process;
  private final ExecutorService pool = Executors.newFixedThreadPool(5, r -> {
    Thread t = new Thread(r, "customer-status");
    t.setDaemon(true);
    return t;
  });

  public CustomerService(OrderRepository orders, ReturnRepository returns, SupportCaseRepository cases,
      SubscriptionRepository subscriptions, NotificationRepository messages, GiftCardRepository giftCards,
      OrderProcessService process) {
    this.orders = orders;
    this.returns = returns;
    this.cases = cases;
    this.subscriptions = subscriptions;
    this.messages = messages;
    this.giftCards = giftCards;
    this.process = process;
  }

  /** {@code spent}: what their completed orders paid. */
  public record Summary(String email, long orders, BigDecimal spent, long running, Instant lastOrderAt) {}

  public record Totals(long orders, long running, long completed, long notCompleted, BigDecimal spent,
      BigDecimal refunded, long returns, long cases, long giftCards, BigDecimal giftCardBalance) {}

  /** An order in progress; {@code steps} and {@code incident} come from Camunda. */
  public record Running(String orderId, OrderStatus status, BigDecimal toPay, Instant createdAt, List<String> steps,
      boolean incident) {}

  /** A return, case or subscription that isn't finished. */
  public record Open(String type, String id, String orderId, String status, String what, Instant since) {}

  /** {@code type}: ORDER, RETURN, CASE, SUBSCRIPTION or MESSAGE; {@code subjectType} and {@code id}: what to open. */
  public record Event(Instant at, String type, String subjectType, String id, String what, String detail) {}

  public record Customer(String email, String tier, Instant firstOrderAt, Instant lastOrderAt, Totals totals,
      List<Running> running, long moreRunning, List<Open> open, List<Event> history) {}

  /** The customers whose address contains the text, the latest to order first. */
  public List<Summary> search(String text, int limit) {
    String like = "%" + (text == null ? "" : text.strip().toLowerCase(Locale.ROOT))
        .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    return orders.customers(like, FINISHED, PageRequest.of(0, limit)).stream()
        .map(r -> new Summary((String) r[0], number(r[1]), money(r[2]), number(r[3]), (Instant) r[4])).toList();
  }

  public Customer get(String address) {
    String email = address.strip().toLowerCase(Locale.ROOT);
    List<OrderEntity> recent = orders.ofCustomer(email, PageRequest.of(0, RECENT));
    List<SubscriptionEntity> subs = subscriptions.ofCustomer(email);
    if (recent.isEmpty() && subs.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No customer " + address + ".");
    }
    List<ReturnEntity> returned = returns.ofCustomer(email);
    List<SupportCaseEntity> helped = cases.ofCustomer(email);

    long all = 0, inProgress = 0, completed = 0;
    BigDecimal spent = BigDecimal.ZERO;
    for (Object[] row : orders.countAndSumByStatusOf(email)) {
      OrderStatus status = (OrderStatus) row[0];
      all += number(row[1]);
      if (status == OrderStatus.COMPLETED) {
        completed += number(row[1]);
        spent = spent.add(money(row[2]));
      } else if (!status.isFinal()) {
        inProgress += number(row[1]);
      }
    }
    Object[] cards = giftCards.receivedBy(email).get(0);
    Totals totals = new Totals(all, inProgress, completed, all - inProgress - completed, money(spent),
        money(returned.stream().filter(r -> r.getStatus() == ReturnStatus.REFUNDED && r.getRefundAmount() != null)
            .map(ReturnEntity::getRefundAmount).reduce(BigDecimal.ZERO, BigDecimal::add)),
        returned.size(), helped.size(), number(cards[0]), money(cards[1]));

    List<Running> running = running(email);
    return new Customer(email, recent.isEmpty() ? subs.get(0).getCustomerTier() : recent.get(0).getCustomerTier(),
        all == 0 ? null : all <= recent.size() ? recent.get(recent.size() - 1).getCreatedAt() : firstOrder(email, all),
        recent.isEmpty() ? null : recent.get(0).getCreatedAt(), totals, running, inProgress - running.size(),
        open(returned, helped, subs), history(recent, returned, helped, subs, email));
  }

  private Instant firstOrder(String email, long all) {
    return orders.ofCustomer(email, PageRequest.of((int) Math.min(Integer.MAX_VALUE, all - 1), 1)).stream()
        .map(OrderEntity::getCreatedAt).findFirst().orElse(null);
  }

  private List<Running> running(String email) {
    List<OrderEntity> found = orders.runningOfCustomer(email, FINISHED, PageRequest.of(0, LIVE_ORDERS));
    Map<String, CompletableFuture<ProcessStatus>> live = new java.util.HashMap<>();
    found.forEach(o -> live.put(o.getOrderId(),
        CompletableFuture.supplyAsync(() -> process.status(o.getProcessInstanceKey(), false), pool)));
    return found.stream().map(o -> {
      ProcessStatus s = live.get(o.getOrderId()).join();
      return new Running(o.getOrderId(), o.getStatus(), o.getTotal() == null ? o.getAmount() : o.getTotal(),
          o.getCreatedAt(),
          s.activeSteps().stream().map(step -> step.elementName() == null ? step.elementId() : step.elementName())
              .distinct().toList(),
          s.hasIncident());
    }).toList();
  }

  private static List<Open> open(List<ReturnEntity> returned, List<SupportCaseEntity> helped,
      List<SubscriptionEntity> subs) {
    List<Open> open = new ArrayList<>();
    helped.stream().filter(c -> !"CLOSED".equals(c.getStatus())).forEach(c -> open.add(
        new Open("CASE", c.getCaseId(), c.getOrderId(), c.getStatus(), c.getTopic(), c.getCreatedAt())));
    returned.stream().filter(r -> !r.getStatus().isFinal()).forEach(r -> open.add(
        new Open("RETURN", r.getReturnId(), r.getOrderId(), r.getStatus().name(), r.getReason(), r.getCreatedAt())));
    subs.stream().filter(s -> !SubscriptionStatus.FINAL.contains(s.getStatus())).forEach(s -> open.add(
        new Open("SUBSCRIPTION", s.getSubscriptionId(), s.getLastOrderId(), s.getStatus(), s.getInterval(), s.getCreatedAt())));
    return open;
  }

  private List<Event> history(List<OrderEntity> recent, List<ReturnEntity> returned, List<SupportCaseEntity> helped,
      List<SubscriptionEntity> subs, String email) {
    List<Event> events = new ArrayList<>();
    for (OrderEntity o : recent) {
      events.add(new Event(o.getCreatedAt(), "ORDER", "ORDER", o.getOrderId(), "PLACED",
          money(o.getTotal() == null ? o.getAmount() : o.getTotal()).toPlainString()));
      if (o.getCompletedAt() != null) {
        events.add(new Event(o.getCompletedAt(), "ORDER", "ORDER", o.getOrderId(), o.getStatus().name(), null));
      }
    }
    for (ReturnEntity r : returned) {
      events.add(new Event(r.getCreatedAt(), "RETURN", "RETURN", r.getReturnId(), "REQUESTED", r.getReason()));
      if (r.getStatus().isFinal()) {
        events.add(new Event(r.getUpdatedAt(), "RETURN", "RETURN", r.getReturnId(), r.getStatus().name(),
            r.getRefundAmount() == null ? null : money(r.getRefundAmount()).toPlainString()));
      }
    }
    for (SupportCaseEntity c : helped) {
      events.add(new Event(c.getCreatedAt(), "CASE", "CASE", c.getCaseId(), "OPENED", c.getTopic()));
      if (c.getClosedAt() != null) {
        events.add(new Event(c.getClosedAt(), "CASE", "CASE", c.getCaseId(), "CLOSED", c.getResolution()));
      }
    }
    for (SubscriptionEntity s : subs) {
      events.add(new Event(s.getCreatedAt(), "SUBSCRIPTION", "SUBSCRIPTION", s.getSubscriptionId(), "STARTED", s.getInterval()));
      if (s.getEndedAt() != null) {
        events.add(new Event(s.getEndedAt(), "SUBSCRIPTION", "SUBSCRIPTION", s.getSubscriptionId(), s.getStatus(), null));
      }
    }
    messages.sentTo(email, PageRequest.of(0, RECENT)).forEach(n -> events.add(
        new Event(n.getSentAt(), "MESSAGE", n.getSubjectType(), n.getSubjectId(), n.getTemplate(), n.getText())));
    events.removeIf(e -> e.at() == null);
    events.sort(Comparator.comparing(Event::at).reversed());
    return List.copyOf(events.subList(0, Math.min(HISTORY, events.size())));
  }

  private static long number(Object value) {
    return value == null ? 0 : ((Number) value).longValue();
  }

  private static BigDecimal money(Object value) {
    return (value == null ? BigDecimal.ZERO : new BigDecimal(value.toString())).setScale(2, RoundingMode.HALF_UP);
  }
}
