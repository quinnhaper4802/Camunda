package com.example.orders.suppliers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * A supplier the restock process asks for quotes. The three suppliers are simulated: each has its
 * own price level, delivery speed and answering speed (see {@link SupplierSimulator}).
 *
 * @param priceFactor price compared to the standard list price
 * @param leadTimeFactor delivery time compared to app.inventory.supplier-lead-time
 * @param minAnswerMillis fastest time to answer a request for quotes (simulation)
 * @param maxAnswerMillis slowest time to answer (simulation)
 */
public record Supplier(String id, String name, double priceFactor, double leadTimeFactor,
    int minAnswerMillis, int maxAnswerMillis) {

  /** Standard price, cheap but slow to answer, expensive but fast to deliver. */
  public static final List<Supplier> ALL = List.of(
      new Supplier("ACME", "ACME Wholesale", 1.00, 1.0, 2_000, 4_000),
      new Supplier("BOLT", "Bolt Express", 1.20, 0.4, 1_000, 3_000),
      new Supplier("CARGO", "Cargo Direct", 0.85, 1.5, 6_000, 12_000));

  public static Optional<Supplier> byId(String id) {
    return ALL.stream().filter(s -> s.id().equalsIgnoreCase(id)).findFirst();
  }

  public static List<String> ids() {
    return ALL.stream().map(Supplier::id).toList();
  }

  /** This supplier's price per unit (simulated: a stable list price per SKU, 4 to 50 EUR, times the factor). */
  public BigDecimal unitPrice(String sku) {
    double listPrice = 4 + Math.floorMod(sku.hashCode(), 4_600) / 100.0;
    return BigDecimal.valueOf(listPrice * priceFactor).setScale(2, RoundingMode.HALF_UP);
  }

  /** This supplier's delivery time, based on the standard one (at least 1 second). */
  public Duration leadTime(Duration standard) {
    return Duration.ofSeconds(Math.max(1, Math.round(standard.toSeconds() * leadTimeFactor)));
  }
}
