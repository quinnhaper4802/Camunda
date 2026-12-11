package com.example.orders.order;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales per day, customer tier, country and source. An order counts on the day it was placed. Its money
 * counts once it is completed, so the last days still grow while their orders run.
 */
@Service
public class SalesReport {

  static final int TOP_CUSTOMERS = 5;

  /** {@code revenue}: what completed orders paid after discounts, before refunds. */
  public record Day(LocalDate day, long orders, long completed, BigDecimal revenue) {}

  /** {@code average}: per completed order, null without any. {@code refunded}: paid back on these orders since. */
  public record Totals(long orders, long completed, long running, long failed, BigDecimal revenue, BigDecimal discounts,
      BigDecimal refunded, BigDecimal average) {}

  public record Group(String name, long orders, long completed, BigDecimal revenue) {}

  /** {@code before}: as many days right before {@code from}. */
  public record Report(LocalDate from, LocalDate to, String zone, List<Day> days, Totals now, Totals before,
      List<Group> tiers, List<Group> countries, List<Group> sources, List<Group> customers) {}

  private record Row(LocalDate day, OrderStatus status, BigDecimal paid, BigDecimal discount, String tier, String country,
      String source, String customer, BigDecimal refunded) {
    boolean completed() {
      return status == OrderStatus.COMPLETED;
    }

    BigDecimal revenue() {
      return completed() ? paid : BigDecimal.ZERO;
    }
  }

  @PersistenceContext private EntityManager db;
  private final Clock clock;

  @Autowired
  public SalesReport() {
    this(Clock.systemUTC());
  }

  SalesReport(Clock clock) {
    this.clock = clock;
  }

  /** The last {@code days} days up to today, in this time zone. */
  @Transactional(readOnly = true)
  public Report report(int days, ZoneId zone) {
    LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
    LocalDate from = today.minusDays(days - 1L);
    Instant start = from.minusDays(days).atStartOfDay(zone).toInstant();
    Map<String, BigDecimal> refunds = refunds(start);
    List<Row> all = db.createQuery("select o.orderId, o.createdAt, o.status, coalesce(o.total, o.amount), o.discount, "
        + "o.customerTier, o.shippingCountry, o.source, lower(o.customerEmail) from OrderEntity o "
        + "where o.createdAt >= :start", Object[].class).setParameter("start", start).getResultList().stream()
        .map(r -> new Row(LocalDate.ofInstant((Instant) r[1], zone), (OrderStatus) r[2], (BigDecimal) r[3], (BigDecimal) r[4],
            (String) r[5], (String) r[6], (String) r[7], (String) r[8], refunds.getOrDefault((String) r[0], BigDecimal.ZERO)))
        .toList();
    List<Row> now = all.stream().filter(r -> !r.day().isBefore(from)).toList();
    Map<LocalDate, List<Row>> byDay = new LinkedHashMap<>();
    from.datesUntil(today.plusDays(1)).forEach(d -> byDay.put(d, new ArrayList<>()));
    now.forEach(r -> byDay.computeIfAbsent(r.day(), d -> new ArrayList<>()).add(r));
    return new Report(from, today, zone.getId(),
        byDay.entrySet().stream().map(e -> new Day(e.getKey(), e.getValue().size(), completed(e.getValue()), revenue(e.getValue()))).toList(),
        totals(now), totals(all.stream().filter(r -> r.day().isBefore(from)).toList()),
        groups(now, r -> r.tier()), groups(now, r -> r.country() == null ? "not given" : r.country()), groups(now, Row::source),
        groups(now, Row::customer).stream().filter(g -> g.revenue().signum() > 0).limit(TOP_CUSTOMERS).toList());
  }

  /** Per order placed since {@code start}: accepted returns, and refunds from support cases. */
  private Map<String, BigDecimal> refunds(Instant start) {
    Map<String, BigDecimal> refunds = new LinkedHashMap<>();
    for (String query : List.of(
        "select t.orderId, sum(t.refundAmount) from ReturnEntity t, OrderEntity o where o.orderId = t.orderId "
            + "and o.createdAt >= :start and cast(t.status as string) = 'REFUNDED' and t.refundAmount is not null group by t.orderId",
        "select a.orderId, sum(a.amount) from SupportActionEntity a, OrderEntity o where o.orderId = a.orderId "
            + "and o.createdAt >= :start and a.kind = 'REFUND' and a.status = 'DONE' and a.amount is not null group by a.orderId")) {
      for (Object[] r : db.createQuery(query, Object[].class).setParameter("start", start).getResultList()) {
        refunds.merge((String) r[0], (BigDecimal) r[1], BigDecimal::add);
      }
    }
    return refunds;
  }

  private static Totals totals(List<Row> rows) {
    long completed = completed(rows);
    long running = rows.stream().filter(r -> !r.status().isFinal()).count();
    BigDecimal revenue = revenue(rows);
    return new Totals(rows.size(), completed, running, rows.size() - completed - running, revenue,
        sum(rows.stream().filter(Row::completed).map(Row::discount).toList()),
        sum(rows.stream().filter(Row::completed).map(Row::refunded).toList()),
        completed == 0 ? null : revenue.divide(BigDecimal.valueOf(completed), 2, RoundingMode.HALF_UP));
  }

  /** Most revenue first. */
  private static List<Group> groups(List<Row> rows, Function<Row, String> by) {
    Map<String, List<Row>> groups = new LinkedHashMap<>();
    rows.forEach(r -> groups.computeIfAbsent(by.apply(r), k -> new ArrayList<>()).add(r));
    return groups.entrySet().stream()
        .map(e -> new Group(e.getKey(), e.getValue().size(), completed(e.getValue()), revenue(e.getValue())))
        .sorted(Comparator.comparing(Group::revenue).thenComparing(Group::orders).reversed()
            .thenComparing(g -> g.name().toLowerCase(Locale.ROOT)))
        .toList();
  }

  private static long completed(List<Row> rows) {
    return rows.stream().filter(Row::completed).count();
  }

  private static BigDecimal revenue(List<Row> rows) {
    return sum(rows.stream().map(Row::revenue).toList());
  }

  private static BigDecimal sum(List<BigDecimal> values) {
    return values.stream().filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
  }
}
