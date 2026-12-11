package com.example.orders.inventory;

import com.example.orders.inventory.StockReservationEntity.Status;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What customers wanted: units sold, missed for lack of stock and sent back per product, and how long
 * today's stock lasts if they go on ordering like that. Counted from the stock reservations, which is where
 * the "Reserve stock" job recorded every order line, also the ones it couldn't serve.
 */
@Service
public class ProductDemand {

  /**
   * {@code sold}: shipped; {@code open}: reserved for running orders; {@code givenUp}: put back because the
   * order didn't go through; {@code missed}: ordered when there wasn't enough stock; {@code returned}: of the
   * sold units, those in refunded returns; {@code daysLeft}: null when nothing was sold or taken.
   */
  public record Product(String sku, String name, int stock, int reorderLevel, boolean recalled, long orders,
      long sold, long open, long givenUp, long missed, long returned, double perDay, Double daysLeft) {}

  /** {@code days}: what the rate is based on; shorter than asked when the first order is younger. */
  public record Report(Instant from, Instant to, double days, List<Product> products, int more, long sold, long missed,
      long returned) {}

  private record Row(Map<Status, Long> units, long[] orders) {}

  @PersistenceContext private EntityManager db;
  private final ProductRepository products;
  private final Clock clock;

  @Autowired
  public ProductDemand(ProductRepository products) {
    this(products, Clock.systemUTC());
  }

  ProductDemand(ProductRepository products, Clock clock) {
    this.products = products;
    this.clock = clock;
  }

  /** The {@code limit} products most asked for, of orders placed in the last {@code days} days. */
  @Transactional(readOnly = true)
  public Report report(int days, int limit) {
    Instant now = clock.instant();
    Instant from = now.minus(Duration.ofDays(days));
    Map<String, Row> rows = new HashMap<>();
    for (Object[] r : db.createQuery("select r.sku, r.status, sum(r.quantity), count(distinct r.orderId) "
        + "from StockReservationEntity r, OrderEntity o where o.orderId = r.orderId and o.createdAt >= :from "
        + "group by r.sku, r.status", Object[].class).setParameter("from", from).getResultList()) {
      Row row = rows.computeIfAbsent((String) r[0], k -> new Row(new HashMap<>(), new long[1]));
      row.units().merge((Status) r[1], (Long) r[2], Long::sum);
      row.orders()[0] += (Long) r[3];
    }
    Map<String, Long> returned = new HashMap<>();
    for (Object[] r : db.createQuery("select r.sku, sum(r.quantity) from StockReservationEntity r, OrderEntity o "
        + "where o.orderId = r.orderId and o.createdAt >= :from and r.status = :sold and exists (select 1 from ReturnEntity t "
        + "where t.orderId = r.orderId and cast(t.status as string) = 'REFUNDED') group by r.sku", Object[].class)
        .setParameter("from", from).setParameter("sold", Status.COMMITTED).getResultList()) {
      returned.put((String) r[0], (Long) r[1]);
    }
    Instant first = db.createQuery("select min(o.createdAt) from OrderEntity o where o.createdAt >= :from", Instant.class)
        .setParameter("from", from).getSingleResult();
    double span = days(first == null ? from : first, now, days);

    Map<String, ProductEntity> known = new HashMap<>();
    products.findAll().forEach(p -> known.put(p.getSku(), p));
    List<Product> all = rows.entrySet().stream().map(e -> {
      ProductEntity p = known.get(e.getKey());
      Map<Status, Long> u = e.getValue().units();
      long sold = u.getOrDefault(Status.COMMITTED, 0L);
      long open = u.getOrDefault(Status.RESERVED, 0L);
      double perDay = (sold + open) / span;
      int stock = p == null ? 0 : p.getStock();
      return new Product(e.getKey(), p == null ? e.getKey() : p.getName(), stock, p == null ? 0 : p.getReorderLevel(),
          p != null && p.isRecalled(), e.getValue().orders()[0], sold, open, u.getOrDefault(Status.RELEASED, 0L),
          u.getOrDefault(Status.UNAVAILABLE, 0L), returned.getOrDefault(e.getKey(), 0L), round(perDay),
          perDay == 0 ? null : round(stock / perDay));
    }).sorted(Comparator.comparingLong((Product p) -> p.sold() + p.open() + p.missed()).reversed()
        .thenComparing(Product::sku)).toList();
    return new Report(from, now, round(span), all.subList(0, Math.min(limit, all.size())), Math.max(0, all.size() - limit),
        all.stream().mapToLong(Product::sold).sum(), all.stream().mapToLong(Product::missed).sum(),
        all.stream().mapToLong(Product::returned).sum());
  }

  /** At least one day, so a shop that opened an hour ago doesn't seem to sell 24 times as much. */
  static double days(Instant first, Instant now, int asked) {
    return Math.min(asked, Math.max(1, Duration.between(first, now).toMinutes() / 1440.0));
  }

  private static double round(double value) {
    return Math.round(value * 10) / 10.0;
  }
}
