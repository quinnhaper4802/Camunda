package com.example.orders.process;

import com.example.orders.order.OrderConflictException;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.Timeline.Entry;
import com.example.orders.process.Timeline.InstanceView;
import io.camunda.client.api.search.enums.ElementInstanceType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Two orders side by side: what differs in the orders themselves, which steps only one of them went
 * through, and where one took longer. It answers "why did this one go differently?" without reading two
 * timelines at once.
 */
@Service
public class OrderComparison {

  public record Side(String orderId, String status, Instant startedAt, Integer version, Integer shippingVersion, Long durationMs, boolean running,
      boolean truncated) {}

  /** Something that isn't the same in both orders. */
  public record Difference(String what, String left, String right) {}

  /** {@code afterMs}: how long after its order started the step began. */
  public record At(String state, Long afterMs, Long durationMs, boolean incident) {}

  /** {@code times}: the how-manieth time this step ran; {@code left} or {@code right} is null when that order didn't run it. */
  public record Row(String processId, String elementId, String name, String type, int times, boolean container, At left, At right) {}

  /** {@code splitAt}: the first step that only one of the two went through, in the order of the rows. */
  public record Comparison(Side left, Side right, List<Difference> differences, List<Row> rows, int onlyLeft, int onlyRight, String splitAt,
      List<Row> slowerOrFaster) {}

  private final OrderService orders;
  private final Timeline timeline;

  public OrderComparison(OrderService orders, Timeline timeline) {
    this.orders = orders;
    this.timeline = timeline;
  }

  public Comparison compare(String leftId, String rightId) {
    if (leftId.equals(rightId)) {
      throw new OrderConflictException("Pick two different orders to compare.");
    }
    OrderEntity left = orders.get(leftId);
    OrderEntity right = orders.get(rightId);
    Timeline.View l = history(left);
    Timeline.View r = history(right);
    List<Row> rows = align(l.entries(), r.entries(), start(l), start(r));
    List<Row> steps = rows.stream().filter(x -> !x.container()).toList();
    return new Comparison(side(left, l), side(right, r), differences(left, right), rows,
        (int) steps.stream().filter(x -> x.right() == null).count(), (int) steps.stream().filter(x -> x.left() == null).count(),
        steps.stream().filter(x -> x.left() == null || x.right() == null).map(Row::name).findFirst().orElse(null), gaps(steps));
  }

  private Timeline.View history(OrderEntity order) {
    Timeline.View view = timeline.of(order.getProcessInstanceKey());
    if (!view.available()) {
      throw new OrderConflictException("Order " + order.getOrderId() + " can't be compared: " + view.message());
    }
    return view;
  }

  private static Instant start(Timeline.View view) {
    return view.instances().get(0).startedAt();
  }

  private static Side side(OrderEntity order, Timeline.View view) {
    InstanceView root = view.instances().get(0);
    return new Side(order.getOrderId(), order.getStatus().name(), root.startedAt(), root.version(),
        view.instances().stream().skip(1).map(InstanceView::version).findFirst().orElse(null), root.durationMs(), root.endedAt() == null,
        view.instances().stream().anyMatch(InstanceView::truncated));
  }

  /** The left order's steps with the right order's put next to them; a step only the right one ran comes after the one before it. */
  static List<Row> align(List<Entry> left, List<Entry> right, Instant leftStart, Instant rightStart) {
    List<String> keys = new ArrayList<>();
    Map<String, Entry> l = new HashMap<>();
    Map<String, Entry> r = new HashMap<>();
    Map<String, Integer> times = new HashMap<>();
    for (Entry e : left) {
      String key = key(e, times);
      l.put(key, e);
      keys.add(key);
    }
    times.clear();
    int at = -1;
    for (Entry e : right) {
      String key = key(e, times);
      r.put(key, e);
      if (l.containsKey(key)) {
        at = keys.indexOf(key);
      } else {
        keys.add(++at, key);
      }
    }
    return keys.stream().map(key -> {
      Entry any = l.getOrDefault(key, r.get(key));
      return new Row(any.processId(), any.elementId(), any.name(), any.type(), Integer.parseInt(key.substring(key.lastIndexOf('#') + 1)),
          Timeline.CONTAINERS.contains(ElementInstanceType.valueOf(any.type())), at(l.get(key), leftStart), at(r.get(key), rightStart));
    }).toList();
  }

  private static String key(Entry e, Map<String, Integer> times) {
    String step = e.processId() + "|" + e.elementId();
    return step + "#" + times.merge(step, 1, Integer::sum);
  }

  private static At at(Entry e, Instant start) {
    return e == null ? null : new At(e.state(), e.startedAt() == null || start == null ? null : Duration.between(start, e.startedAt()).toMillis(),
        e.durationMs(), e.incident() != null);
  }

  /** The steps both ran where the times are furthest apart (a second at least). */
  static List<Row> gaps(List<Row> steps) {
    return steps.stream().filter(x -> x.left() != null && x.right() != null && gap(x) >= 1000)
        .sorted(java.util.Comparator.comparingLong(OrderComparison::gap).reversed()).limit(3).toList();
  }

  private static long gap(Row x) {
    return x.left().durationMs() == null || x.right().durationMs() == null ? 0 : Math.abs(x.left().durationMs() - x.right().durationMs());
  }

  static List<Difference> differences(OrderEntity a, OrderEntity b) {
    List<Difference> d = new ArrayList<>();
    add(d, "Status", a.getStatus(), b.getStatus());
    add(d, "Customer tier", a.getCustomerTier(), b.getCustomerTier());
    add(d, "Amount", money(a.getAmount()), money(b.getAmount()));
    add(d, "Discount", money(a.getDiscount()), money(b.getDiscount()));
    add(d, "Promo code", a.getPromoCode(), b.getPromoCode());
    add(d, "Paid by gift card", money(a.getGiftCardAmount()), money(b.getGiftCardAmount()));
    add(d, "Approvals needed", a.getApprovalsNeeded(), b.getApprovalsNeeded());
    add(d, "Source", a.getSource(), b.getSource());
    return d;
  }

  private static void add(List<Difference> d, String what, Object a, Object b) {
    String left = a == null ? null : String.valueOf(a);
    String right = b == null ? null : String.valueOf(b);
    if (!Objects.equals(left, right)) {
      d.add(new Difference(what, left, right));
    }
  }

  private static String money(BigDecimal value) {
    return value == null || value.signum() == 0 ? null : value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + " EUR";
  }
}
