package com.example.orders.stockreport;

import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductRepository;
import com.example.orders.inventory.StockReservationEntity.Status;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Builds and stores the stock report that the stock-report process runs. */
@Service
public class StockReportService {

  /** The time cycle of the timer start event in stock-report.bpmn (StockReportServiceTest checks they match). */
  public static final String SCHEDULE = "R/PT5M";

  public static final String SCHEDULED = "schedule";
  public static final String REQUESTED = "request";

  private static final List<Status> SOLD = List.of(Status.RESERVED, Status.COMMITTED);

  /** What a finding is about, in the order the report lists them. */
  public enum Kind { OUT_OF_STOCK, LOW_NOT_REORDERED, LOW_REORDERING, SLOW_MOVER }

  /** One line of the report. */
  public record Finding(Kind kind, String sku, String text) {
    String toLine() {
      return kind + "|" + sku + "|" + text.replace('\n', ' ');
    }

    static Finding fromLine(String line) {
      String[] parts = line.split("\\|", 3);
      return new Finding(Kind.valueOf(parts[0]), parts[1], parts.length > 2 ? parts[2] : "");
    }
  }

  /** What the report knows about one product. */
  public record ProductFigures(String sku, String name, int stock, int reorderLevel, boolean reorderable,
      boolean recalled, boolean restockRequested, int soldInWindow, Instant lastActivity) {}

  /** A report as shown in the API and dashboard. */
  public record ReportView(String reportId, String trigger, String requestedBy, Long processInstanceKey,
      int products, int findings, List<Finding> lines, Instant createdAt, Instant notifiedAt) {}

  private final ProductRepository products;
  private final StockReportRepository reports;
  private final EntityManager entityManager;
  private final StockReportProperties properties;

  public StockReportService(ProductRepository products, StockReportRepository reports,
      EntityManager entityManager, StockReportProperties properties) {
    this.products = products;
    this.reports = reports;
    this.entityManager = entityManager;
    this.properties = properties;
  }

  /**
   * "Collect stock figures": looks at every product and stores the report. A retried job for the
   * same process instance gets the report it already wrote.
   */
  @Transactional
  public ReportView collect(String trigger, String requestedBy, Long processInstanceKey) {
    if (processInstanceKey != null) {
      var existing = reports.findFirstByProcessInstanceKey(processInstanceKey);
      if (existing.isPresent()) {
        return view(existing.get());
      }
    }
    Instant now = Instant.now();
    List<ProductFigures> figures = figures(now.minus(properties.slowAfter()));
    List<Finding> found = findings(figures, now, properties.slowAfter());
    StockReportEntity report = reports.save(new StockReportEntity(
        "SR-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT),
        REQUESTED.equals(trigger) ? REQUESTED : SCHEDULED, requestedBy, processInstanceKey,
        figures.size(), found.size(), String.join("\n", found.stream().map(Finding::toLine).toList())));
    prune();
    return view(report);
  }

  /** "Send report to purchasing" ran: the report was sent. */
  @Transactional
  public ReportView markNotified(String reportId) {
    StockReportEntity report = reports.findById(reportId).orElse(null);
    if (report == null) {
      return null; // pruned in the meantime: nothing to mark
    }
    report.markNotified();
    return view(report);
  }

  @Transactional(readOnly = true)
  public List<ReportView> latest() {
    return reports.findTop10ByOrderByCreatedAtDesc().stream().map(StockReportService::view).toList();
  }

  /**
   * The rules of the report (no database, so it can be tested on its own). Recalled products are
   * left out: the recall process handles them.
   */
  static List<Finding> findings(List<ProductFigures> figures, Instant now, Duration slowAfter) {
    List<Finding> result = new ArrayList<>();
    for (ProductFigures p : figures) {
      if (p.recalled()) {
        continue;
      }
      if (p.stock() == 0) {
        result.add(new Finding(Kind.OUT_OF_STOCK, p.sku(), p.name() + ": out of stock, "
            + (p.restockRequested() ? "restock running" : p.reorderable() ? "not reordered yet" : "discontinued")));
      } else if (p.reorderable() && p.stock() <= p.reorderLevel()) {
        result.add(p.restockRequested()
            ? new Finding(Kind.LOW_REORDERING, p.sku(), p.name() + ": " + p.stock() + " left (reorder level "
                + p.reorderLevel() + "), restock running")
            : new Finding(Kind.LOW_NOT_REORDERED, p.sku(), p.name() + ": " + p.stock() + " left (reorder level "
                + p.reorderLevel() + ") and not reordered"));
      } else if (p.soldInWindow() == 0 && (p.lastActivity() == null || p.lastActivity().isBefore(now.minus(slowAfter)))) {
        result.add(new Finding(Kind.SLOW_MOVER, p.sku(), p.name() + ": " + p.stock()
            + " in stock, nothing sold in the last " + human(slowAfter)));
      }
    }
    result.sort(Comparator.comparing(Finding::kind).thenComparing(Finding::sku));
    return result;
  }

  static String human(Duration d) {
    if (d.toDaysPart() > 0 && d.toHoursPart() == 0 && d.toMinutesPart() == 0) {
      return d.toDays() == 1 ? "day" : d.toDays() + " days";
    }
    if (d.toMinutes() >= 60 && d.toMinutesPart() == 0) {
      return d.toHours() == 1 ? "hour" : d.toHours() + " hours";
    }
    if (d.toSeconds() >= 60 && d.toSecondsPart() == 0) {
      return d.toMinutes() == 1 ? "minute" : d.toMinutes() + " minutes";
    }
    return d.toSeconds() + " seconds";
  }

  private List<ProductFigures> figures(Instant since) {
    Map<String, Integer> sold = new HashMap<>();
    for (Object[] row : entityManager.createQuery("select r.sku, sum(r.quantity) from StockReservationEntity r "
            + "where r.status in :sold and r.updatedAt >= :since group by r.sku", Object[].class)
        .setParameter("sold", SOLD).setParameter("since", since).getResultList()) {
      sold.put((String) row[0], ((Number) row[1]).intValue());
    }
    Map<String, Instant> lastSale = new HashMap<>();
    for (Object[] row : entityManager.createQuery("select r.sku, max(r.updatedAt) from StockReservationEntity r "
            + "where r.status in :sold group by r.sku", Object[].class)
        .setParameter("sold", SOLD).getResultList()) {
      lastSale.put((String) row[0], (Instant) row[1]);
    }
    List<ProductFigures> result = new ArrayList<>();
    for (ProductEntity p : products.findAllByOrderBySkuAsc()) {
      // No sale yet: count from the last stock change, so a product that was just added isn't "slow"
      Instant lastActivity = lastSale.getOrDefault(p.getSku(), p.getUpdatedAt());
      result.add(new ProductFigures(p.getSku(), p.getName(), p.getStock(), p.getReorderLevel(), !p.isDiscontinued(),
          p.isRecalled(), p.isRestockRequested(), sold.getOrDefault(p.getSku(), 0), lastActivity));
    }
    return result;
  }

  private void prune() {
    List<StockReportEntity> all = reports.findAllByOrderByCreatedAtDesc();
    if (all.size() > properties.keep()) {
      reports.deleteAll(all.subList(properties.keep(), all.size()));
    }
  }

  private static ReportView view(StockReportEntity r) {
    List<Finding> lines = r.getLines().isBlank() ? List.of()
        : r.getLines().lines().map(Finding::fromLine).toList();
    return new ReportView(r.getReportId(), r.getTrigger(), r.getRequestedBy(), r.getProcessInstanceKey(),
        r.getProducts(), r.getFindings(), lines, r.getCreatedAt(), r.getNotifiedAt());
  }
}
