package com.example.orders.customers;

import com.example.orders.order.OrderStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customers sorted into segments by recency, frequency and spend (RFM): when they last bought, how often
 * and how much, each scored 1 to 5 against the other customers. Only completed orders count as buying.
 */
@Service
public class CustomerSegments {

  /** The segments in the order they're checked: the first that fits wins. */
  public enum Segment {
    CHAMPIONS("Champions", "Bought lately, often and the most"),
    LOYAL("Loyal", "Buy often; not always lately"),
    NEW("New", "First order lately"),
    PROMISING("Promising", "Bought lately, more than once"),
    AT_RISK("At risk", "Used to buy often, not lately"),
    LOST("Lost", "Bought little, long ago"),
    NEEDS_ATTENTION("Needs attention", "In between: neither lately nor often");

    public final String label;
    public final String description;

    Segment(String label, String description) {
      this.label = label;
      this.description = description;
    }

    static Segment of(int r, int f, int m, long orders) {
      if (r >= 4 && f >= 4 && m >= 4) return CHAMPIONS;
      if (f >= 4 && r >= 3) return LOYAL;
      if (r >= 4 && orders == 1) return NEW;
      if (r >= 4) return PROMISING;
      if (r <= 2 && f >= 3) return AT_RISK;
      if (r <= 2) return LOST;
      return NEEDS_ATTENTION;
    }
  }

  /** {@code r}, {@code f}, {@code m}: 1 (lowest fifth of the customers) to 5 (highest fifth). */
  public record Member(String email, long orders, BigDecimal spent, Instant lastOrderAt, long daysSince, int r, int f,
      int m) {}

  public record Group(Segment segment, String label, String description, int customers, BigDecimal spent,
      double share, List<Member> members) {}

  /** {@code noPurchase}: customers who ordered in the period but whose orders all failed or still run. */
  public record Report(int days, int customers, int noPurchase, BigDecimal spent, List<Group> segments) {}

  @PersistenceContext private EntityManager db;

  @Transactional(readOnly = true)
  public Report report(int days, int membersPerSegment, Instant now) {
    Instant from = now.minus(Duration.ofDays(days));
    List<Member> raw = new ArrayList<>();
    for (Object[] row : db.createQuery("select lower(o.customerEmail), count(o), sum(coalesce(o.total, o.amount)), "
        + "max(o.createdAt) from OrderEntity o where o.status = :done and o.createdAt >= :from "
        + "group by lower(o.customerEmail)", Object[].class)
        .setParameter("done", OrderStatus.COMPLETED).setParameter("from", from).getResultList()) {
      Instant last = (Instant) row[3];
      raw.add(new Member((String) row[0], (Long) row[1], ((BigDecimal) row[2]).setScale(2, RoundingMode.HALF_UP), last,
          Math.max(0, Duration.between(last, now).toDays()), 0, 0, 0));
    }
    long ordering = db.createQuery("select count(distinct lower(o.customerEmail)) from OrderEntity o "
        + "where o.createdAt >= :from", Long.class).setParameter("from", from).getSingleResult();

    // Recency counts in seconds so that two orders on the same day still rank
    double[] recency = values(raw, x -> -Duration.between(x.lastOrderAt(), now).toSeconds());
    double[] frequency = values(raw, Member::orders);
    double[] money = values(raw, x -> x.spent().doubleValue());
    Map<Segment, List<Member>> bySegment = new LinkedHashMap<>();
    Arrays.stream(Segment.values()).forEach(s -> bySegment.put(s, new ArrayList<>()));
    for (Member x : raw) {
      int r = score(recency, -Duration.between(x.lastOrderAt(), now).toSeconds());
      int f = score(frequency, x.orders());
      int m = score(money, x.spent().doubleValue());
      bySegment.get(Segment.of(r, f, m, x.orders()))
          .add(new Member(x.email(), x.orders(), x.spent(), x.lastOrderAt(), x.daysSince(), r, f, m));
    }
    BigDecimal total = raw.stream().map(Member::spent).reduce(BigDecimal.ZERO, BigDecimal::add);
    List<Group> groups = bySegment.entrySet().stream().map(e -> {
      List<Member> members = e.getValue();
      BigDecimal spent = members.stream().map(Member::spent).reduce(BigDecimal.ZERO, BigDecimal::add);
      return new Group(e.getKey(), e.getKey().label, e.getKey().description, members.size(), spent,
          raw.isEmpty() ? 0 : Math.round(members.size() * 1000.0 / raw.size()) / 10.0,
          members.stream().sorted(Comparator.comparing(Member::spent).reversed().thenComparing(Member::email))
              .limit(membersPerSegment).toList());
    }).toList();
    return new Report(days, raw.size(), (int) Math.max(0, ordering - raw.size()), total, groups);
  }

  private static double[] values(List<Member> members, ToDoubleFunction<Member> value) {
    return members.stream().mapToDouble(value).sorted().toArray();
  }

  /** 1 + the fifth of the customers this value is above: the share of values strictly lower, in fifths. */
  static int score(double[] sorted, double value) {
    int lower = 0;
    while (lower < sorted.length && sorted[lower] < value) lower++;
    return sorted.length == 0 ? 1 : 1 + Math.min(4, (int) (lower * 5L / sorted.length));
  }
}
