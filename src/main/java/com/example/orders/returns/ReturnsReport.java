package com.example.orders.returns;

import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductRepository;
import com.example.orders.inventory.StockReservationEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Why orders come back and which products do. It starts from the orders delivered in a period and looks at
 * the returns of exactly these, so a rate compares the same orders above and below the line.
 */
@Service
public class ReturnsReport {

  /** {@code open}: not decided yet. */
  public record Reason(String reason, long returns, long refunded, long rejected, long expired, long open, BigDecimal money) {}

  /** {@code returned}: units in refunded returns. {@code rate}: of the units delivered, in percent. */
  public record Product(String sku, String name, long delivered, long returned, double rate, String topReason) {}

  /**
   * {@code rate}: delivered orders with a refunded return, in percent; null without deliveries.
   * {@code medianSeconds}: from the request to the decision, of returns that the warehouse inspected.
   */
  public record Report(int days, long delivered, long returns, long refunded, Double rate, BigDecimal money, long restocked,
      Long medianSeconds, Map<String, Long> conditions, List<Reason> reasons, List<Product> products) {}

  @PersistenceContext private EntityManager db;
  private final ProductRepository products;

  public ReturnsReport(ProductRepository products) {
    this.products = products;
  }

  /** Orders delivered in the last {@code days} days; at most {@code limit} products. */
  @Transactional(readOnly = true)
  public Report report(int days, int limit) {
    Instant from = Instant.now().minus(Duration.ofDays(days));
    long delivered = db.createQuery("select count(o) from OrderEntity o where o.completedAt >= :from", Long.class)
        .setParameter("from", from).getSingleResult();
    List<ReturnEntity> returns = db.createQuery("select r from ReturnEntity r where exists (select 1 from OrderEntity o "
        + "where o.orderId = r.orderId and o.completedAt >= :from) order by r.createdAt", ReturnEntity.class)
        .setParameter("from", from).getResultList();

    Map<String, List<ReturnEntity>> byReason = new HashMap<>();
    Map<String, ReturnEntity> refundedOrders = new HashMap<>();
    Map<String, Long> conditions = new HashMap<>();
    List<Long> seconds = new ArrayList<>();
    for (ReturnEntity r : returns) {
      byReason.computeIfAbsent(r.getReason(), k -> new ArrayList<>()).add(r);
      if (r.getStatus() == ReturnStatus.REFUNDED) {
        refundedOrders.put(r.getOrderId(), r);
      }
      if (r.getCondition() != null) {
        conditions.merge(r.getCondition(), 1L, Long::sum);
        if (r.getStatus().isFinal()) {
          seconds.add(Duration.between(r.getCreatedAt(), r.getUpdatedAt()).toSeconds());
        }
      }
    }
    seconds.sort(null);
    return new Report(days, delivered, returns.size(), refundedOrders.size(),
        delivered == 0 ? null : percent(refundedOrders.size(), delivered), money(returns),
        returns.stream().filter(ReturnEntity::isRestocked).count(), seconds.isEmpty() ? null : seconds.get((seconds.size() - 1) / 2),
        conditions, byReason.entrySet().stream().map(e -> reason(e.getKey(), e.getValue()))
            .sorted(Comparator.comparingLong(Reason::returns).reversed().thenComparing(Reason::reason)).toList(),
        products(from, refundedOrders, limit));
  }

  private static Reason reason(String reason, List<ReturnEntity> returns) {
    return new Reason(reason, returns.size(), count(returns, ReturnStatus.REFUNDED), count(returns, ReturnStatus.REJECTED),
        count(returns, ReturnStatus.EXPIRED), returns.stream().filter(r -> !r.getStatus().isFinal()).count(), money(returns));
  }

  private static long count(List<ReturnEntity> returns, ReturnStatus status) {
    return returns.stream().filter(r -> r.getStatus() == status).count();
  }

  private static BigDecimal money(List<ReturnEntity> returns) {
    return returns.stream().filter(r -> r.getStatus() == ReturnStatus.REFUNDED && r.getRefundAmount() != null)
        .map(ReturnEntity::getRefundAmount).reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
  }

  /** The products of refunded returns. A return is of the whole order, so every item of it counts. */
  private List<Product> products(Instant from, Map<String, ReturnEntity> refundedOrders, int limit) {
    Map<String, Long> delivered = new HashMap<>();
    Map<String, Long> returned = new HashMap<>();
    Map<String, Map<String, Long>> reasons = new HashMap<>();
    Set<String> skus = new HashSet<>();
    for (Object[] row : db.createQuery("select r.orderId, r.sku, sum(r.quantity) from StockReservationEntity r, OrderEntity o "
        + "where o.orderId = r.orderId and o.completedAt >= :from and r.status = :sold group by r.orderId, r.sku", Object[].class)
        .setParameter("from", from).setParameter("sold", StockReservationEntity.Status.COMMITTED).getResultList()) {
      String sku = (String) row[1];
      delivered.merge(sku, (Long) row[2], Long::sum);
      ReturnEntity back = refundedOrders.get((String) row[0]);
      if (back != null) {
        skus.add(sku);
        returned.merge(sku, (Long) row[2], Long::sum);
        reasons.computeIfAbsent(sku, k -> new HashMap<>()).merge(back.getReason(), 1L, Long::sum);
      }
    }
    Map<String, String> names = new HashMap<>();
    products.findAllById(skus).forEach((ProductEntity p) -> names.put(p.getSku(), p.getName()));
    return skus.stream().map(sku -> new Product(sku, names.getOrDefault(sku, sku), delivered.get(sku), returned.get(sku),
            percent(returned.get(sku), delivered.get(sku)), reasons.get(sku).entrySet().stream()
                .max(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey())).orElseThrow().getKey()))
        .sorted(Comparator.comparingLong(Product::returned).reversed().thenComparing(Product::sku)).limit(limit).toList();
  }

  private static double percent(long part, long of) {
    return Math.round(part * 1000.0 / of) / 10.0;
  }
}
