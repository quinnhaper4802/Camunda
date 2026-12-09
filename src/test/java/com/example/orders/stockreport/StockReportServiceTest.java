package com.example.orders.stockreport;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.inventory.InventoryService;
import com.example.orders.stockreport.StockReportService.Finding;
import com.example.orders.stockreport.StockReportService.Kind;
import com.example.orders.stockreport.StockReportService.ProductFigures;
import com.example.orders.stockreport.StockReportService.ReportView;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** The stock report's rules, and storing reports against an in-memory H2 database. */
@DataJpaTest
@Import({StockReportService.class, InventoryService.class, StockReportServiceTest.Settings.class})
class StockReportServiceTest {

  @TestConfiguration
  static class Settings {
    @Bean
    StockReportProperties stockReportProperties() {
      return new StockReportProperties(Duration.ofHours(1), 2);
    }
  }

  private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

  @Autowired private StockReportService reports;
  @Autowired private InventoryService inventory;

  private static ProductFigures product(String sku, int stock, int reorderLevel, boolean reorderable,
      boolean restockRequested, int sold, Instant lastActivity) {
    return new ProductFigures(sku, sku.toLowerCase(), stock, reorderLevel, reorderable, false, restockRequested,
        sold, lastActivity);
  }

  @Test
  void rulesSortFindingsByKind() {
    List<Finding> found = StockReportService.findings(List.of(
        product("SLOW", 40, 5, true, false, 0, NOW.minus(Duration.ofHours(3))),
        product("BUSY", 40, 5, true, false, 6, NOW.minusSeconds(60)),
        product("QUIET-BUT-NEW", 40, 5, true, false, 0, NOW.minus(Duration.ofMinutes(20))),
        product("LOW", 3, 5, true, false, 2, NOW),
        product("LOW-RUNNING", 3, 5, true, true, 2, NOW),
        product("EMPTY", 0, 5, true, false, 1, NOW),
        product("EMPTY-RUNNING", 0, 5, true, true, 1, NOW),
        product("RETIRED", 0, 0, false, false, 0, null),
        new ProductFigures("RECALLED", "recalled", 0, 5, true, true, false, 0, null)),
        NOW, Duration.ofHours(1));

    assertThat(found).extracting(Finding::kind, Finding::sku).containsExactly(
        org.assertj.core.groups.Tuple.tuple(Kind.OUT_OF_STOCK, "EMPTY"),
        org.assertj.core.groups.Tuple.tuple(Kind.OUT_OF_STOCK, "EMPTY-RUNNING"),
        org.assertj.core.groups.Tuple.tuple(Kind.OUT_OF_STOCK, "RETIRED"),
        org.assertj.core.groups.Tuple.tuple(Kind.LOW_NOT_REORDERED, "LOW"),
        org.assertj.core.groups.Tuple.tuple(Kind.LOW_REORDERING, "LOW-RUNNING"),
        org.assertj.core.groups.Tuple.tuple(Kind.SLOW_MOVER, "SLOW"));
    assertThat(found).extracting(Finding::text).containsExactly(
        "empty: out of stock, not reordered yet",
        "empty-running: out of stock, restock running",
        "retired: out of stock, discontinued",
        "low: 3 left (reorder level 5) and not reordered",
        "low-running: 3 left (reorder level 5), restock running",
        "slow: 40 in stock, nothing sold in the last hour");
  }

  @Test
  void durationsReadLikeWords() {
    assertThat(StockReportService.human(Duration.ofHours(1))).isEqualTo("hour");
    assertThat(StockReportService.human(Duration.ofHours(6))).isEqualTo("6 hours");
    assertThat(StockReportService.human(Duration.ofDays(2))).isEqualTo("2 days");
    assertThat(StockReportService.human(Duration.ofMinutes(30))).isEqualTo("30 minutes");
    assertThat(StockReportService.human(Duration.ofSeconds(90))).isEqualTo("90 seconds");
  }

  @Test
  void collectStoresTheReportOncePerInstanceAndKeepsTheNewest() {
    inventory.save("EMPTY", "Empty shelf", 0, 3, 10);
    inventory.save("LOW", "Low thing", 2, 5, 10);
    inventory.save("FINE", "Plenty", 50, 5, 10); // changed just now: not a slow mover yet
    inventory.save("GONE", "Recalled thing", 0, 3, 10);
    inventory.markRecalled("GONE");

    ReportView first = reports.collect(null, null, 100L);
    assertThat(first.trigger()).isEqualTo(StockReportService.SCHEDULED);
    assertThat(first.products()).isEqualTo(4);
    assertThat(first.lines()).extracting(Finding::sku).containsExactly("EMPTY", "LOW");
    assertThat(first.findings()).isEqualTo(2);
    assertThat(first.notifiedAt()).isNull();

    assertThat(reports.collect(null, null, 100L).reportId()).isEqualTo(first.reportId()); // retried job

    ReportView requested = reports.collect(StockReportService.REQUESTED, "anna", 101L);
    assertThat(requested.trigger()).isEqualTo("request");
    assertThat(requested.requestedBy()).isEqualTo("anna");
    assertThat(reports.markNotified(requested.reportId()).notifiedAt()).isNotNull();

    reports.collect(null, null, 102L); // keep = 2: the first report goes
    assertThat(reports.latest()).hasSize(2).extracting(ReportView::reportId).doesNotContain(first.reportId());
    assertThat(reports.markNotified(first.reportId())).isNull();
  }

  @Test
  void scheduleConstantMatchesTheTimerStartEvent() throws Exception {
    try (InputStream bpmn = getClass().getResourceAsStream("/camunda/stock-report.bpmn")) {
      String xml = new String(bpmn.readAllBytes(), StandardCharsets.UTF_8);
      assertThat(xml).contains("<bpmn:timeCycle xsi:type=\"bpmn:tFormalExpression\">"
          + StockReportService.SCHEDULE + "</bpmn:timeCycle>");
    }
  }
}
