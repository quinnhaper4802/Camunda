package com.example.orders.suppliers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** How the suppliers do: who answers in time, at what price, how often each one gets the order. */
@Service
public class SupplierScorecard {

  /**
   * {@code asked}: closed requests only; an open one can still be answered. {@code onTime}: answers that counted,
   * in percent of those asked. {@code medianAnswerMillis}: late answers included, null without answers.
   * {@code abovePercent}: how much its price was above the lowest one of the same request, on average.
   */
  public record Score(String supplier, String name, long asked, long inTime, long late, long noAnswer, Double onTime,
      Long medianAnswerMillis, Double abovePercent, Long leadTimeSeconds, long won, BigDecimal spent) {}

  /** {@code paidForSpeed}: what the orders to the fastest supplier cost more than the lowest quote would have. */
  public record Card(int days, long requests, long ordered, long withoutQuote, BigDecimal spent, BigDecimal paidForSpeed,
      List<Score> suppliers) {}

  private final RfqRepository rfqs;
  private final QuoteRepository quotes;

  public SupplierScorecard(RfqRepository rfqs, QuoteRepository quotes) {
    this.rfqs = rfqs;
    this.quotes = quotes;
  }

  @Transactional(readOnly = true)
  public Card card(int days) {
    Map<String, RfqEntity> closed = rfqs.findByCreatedAtAfter(Instant.now().minus(Duration.ofDays(days))).stream()
        .filter(r -> !RfqEntity.OPEN.equals(r.getStatus()))
        .collect(Collectors.toMap(RfqEntity::getRfqId, r -> r));
    Map<String, List<QuoteEntity>> byRfq = new LinkedHashMap<>();
    quotes.ofRequestsAfter(Instant.now().minus(Duration.ofDays(days))).stream().filter(q -> closed.containsKey(q.getRfqId()))
        .forEach(q -> byRfq.computeIfAbsent(q.getRfqId(), k -> new ArrayList<>()).add(q));

    Map<String, List<QuoteEntity>> bySupplier = new LinkedHashMap<>();
    Supplier.ids().forEach(id -> bySupplier.put(id, new ArrayList<>()));
    Map<String, BigDecimal> lowest = new LinkedHashMap<>();
    BigDecimal paidForSpeed = BigDecimal.ZERO;
    for (var e : byRfq.entrySet()) {
      e.getValue().forEach(q -> bySupplier.computeIfAbsent(q.getSupplier(), k -> new ArrayList<>()).add(q));
      BigDecimal low = e.getValue().stream().filter(SupplierScorecard::inTime).map(QuoteEntity::getUnitPrice)
          .min(Comparator.naturalOrder()).orElse(null);
      if (low == null) {
        continue;
      }
      lowest.put(e.getKey(), low);
      for (QuoteEntity q : e.getValue()) {
        if (QuoteEntity.ACCEPTED.equals(q.getStatus())) {
          paidForSpeed = paidForSpeed.add(q.getUnitPrice().subtract(low).multiply(quantity(closed, q)));
        }
      }
    }
    List<Score> scores = bySupplier.entrySet().stream().map(e -> score(e.getKey(), e.getValue(), closed, lowest))
        .sorted(Comparator.comparingLong(Score::won).reversed().thenComparing(Score::supplier)).toList();
    return new Card(days, closed.size(), closed.values().stream().filter(r -> r.getPurchaseOrderId() != null).count(),
        closed.values().stream().filter(r -> RfqEntity.NO_QUOTE.equals(r.getStatus())).count(),
        scores.stream().map(Score::spent).reduce(BigDecimal.ZERO, BigDecimal::add), money(paidForSpeed), scores);
  }

  private static Score score(String supplier, List<QuoteEntity> asked, Map<String, RfqEntity> rfqs, Map<String, BigDecimal> lowest) {
    List<QuoteEntity> inTime = asked.stream().filter(SupplierScorecard::inTime).toList();
    List<QuoteEntity> won = asked.stream().filter(q -> QuoteEntity.ACCEPTED.equals(q.getStatus())).toList();
    List<Long> answers = asked.stream().filter(q -> q.getAnsweredAt() != null)
        .map(q -> Duration.between(q.getRequestedAt(), q.getAnsweredAt()).toMillis()).sorted().toList();
    var above = inTime.stream().mapToDouble(q -> q.getUnitPrice().doubleValue() / lowest.get(q.getRfqId()).doubleValue() * 100 - 100).average();
    var lead = inTime.stream().mapToLong(QuoteEntity::getLeadTimeSeconds).average();
    return new Score(supplier, Supplier.byId(supplier).map(Supplier::name).orElse(supplier), asked.size(), inTime.size(),
        asked.stream().filter(q -> QuoteEntity.LATE.equals(q.getStatus())).count(),
        asked.stream().filter(q -> QuoteEntity.NO_ANSWER.equals(q.getStatus())).count(),
        asked.isEmpty() ? null : Math.round(inTime.size() * 1000.0 / asked.size()) / 10.0,
        answers.isEmpty() ? null : answers.get((answers.size() - 1) / 2),
        above.isEmpty() ? null : Math.round(above.getAsDouble() * 10) / 10.0,
        lead.isEmpty() ? null : Math.round(lead.getAsDouble()), won.size(),
        money(won.stream().map(q -> q.getUnitPrice().multiply(quantity(rfqs, q))).reduce(BigDecimal.ZERO, BigDecimal::add)));
  }

  private static boolean inTime(QuoteEntity q) {
    return switch (q.getStatus()) {
      case QuoteEntity.ANSWERED, QuoteEntity.ACCEPTED, QuoteEntity.NOT_CHOSEN -> true;
      default -> false;
    };
  }

  private static BigDecimal quantity(Map<String, RfqEntity> rfqs, QuoteEntity q) {
    return BigDecimal.valueOf(rfqs.get(q.getRfqId()).getQuantity());
  }

  private static BigDecimal money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP);
  }
}
