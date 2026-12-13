package com.example.orders.stockcount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.inventory.InventoryService;
import com.example.orders.stockcount.StockCountEntity.Status;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(InventoryService.class)
class StockCountsTest {

  @Autowired private StockCountRepository counts;
  @Autowired private StockCountLineRepository lines;
  @Autowired private InventoryService inventory;
  private StockCounts stockCounts;

  @BeforeEach
  void setUp() {
    stockCounts = new StockCounts(counts, lines, inventory, Clock.systemUTC(), 5);
    inventory.save("CNT-LAMP", "Lamp", 20, 2, 10);
    inventory.save("CNT-CHAIR", "Chair", 8, 2, 10);
    inventory.save("CNT-DESK", "Desk", 3, 1, 5);
  }

  @Test
  void smallDifferencesAreCorrectedOnceToTheStockAsItIsNow() {
    var c = stockCounts.create(List.of("CNT-LAMP", "CNT-CHAIR", " CNT-LAMP"), "api");
    assertThat(c.countId()).matches("CNT-[0-9A-F]{8}");
    assertThat(c.lines()).extracting(StockCounts.Line::sku).containsExactly("CNT-CHAIR", "CNT-LAMP");
    assertThat(c.status()).isEqualTo(Status.COUNTING);

    stockCounts.count(c.countId(), "CNT-LAMP", 18, "kim");      // 2 missing
    stockCounts.count(c.countId(), "CNT-CHAIR", 8, "kim");      // matches
    assertThatThrownBy(() -> stockCounts.count(c.countId(), "CNT-LAMP", 17, "kim")).hasMessageContaining("409").hasMessageContaining("counted already");
    assertThatThrownBy(() -> stockCounts.count(c.countId(), "CNT-DESK", 1, "kim")).hasMessageContaining("404");

    var cmp = stockCounts.compare(c.countId());
    assertThat(cmp.anyDifference()).isTrue();
    assertThat(cmp.needsApproval()).isFalse();
    assertThat(cmp.differences()).singleElement().satisfies(d -> {
      assertThat(d).containsEntry("sku", "CNT-LAMP").containsEntry("difference", -2).containsEntry("books", 20);
    });
    assertThat(stockCounts.get(c.countId()).status()).isEqualTo(Status.CORRECTING);

    inventory.adjust("CNT-LAMP", -5, "ORD-X");                  // an order took 5 after the count
    assertThat(stockCounts.correct(c.countId())).isEqualTo(1);
    assertThat(stockCounts.correct(c.countId())).as("a job that comes again").isZero();
    assertThat(inventory.product("CNT-LAMP").stock()).isEqualTo(13);
    var done = stockCounts.get(c.countId());
    assertThat(done.status()).isEqualTo(Status.CORRECTED);
    assertThat(done.lines()).filteredOn(StockCounts.Line::corrected).extracting(StockCounts.Line::sku).containsExactly("CNT-LAMP");
    assertThat(inventory.movements("CNT-LAMP", 5).movements().get(0).kind()).isEqualTo("CORRECTED");
  }

  @Test
  void bigDifferencesWaitForAManagerAndNoDifferenceMatches() {
    var c = stockCounts.create(List.of("CNT-DESK"), "api");
    stockCounts.count(c.countId(), "CNT-DESK", 9, "kim");
    assertThat(stockCounts.compare(c.countId()).needsApproval()).isTrue();
    stockCounts.deciding(c.countId(), "boss");
    assertThat(stockCounts.get(c.countId()).decidedBy()).isEqualTo("boss");
    stockCounts.ended(c.countId(), Status.REJECTED);
    assertThatThrownBy(() -> stockCounts.deciding(c.countId(), "boss")).hasMessageContaining("409");
    assertThat(inventory.product("CNT-DESK").stock()).isEqualTo(3);

    var same = stockCounts.create(List.of("CNT-CHAIR"), "api");
    stockCounts.count(same.countId(), "CNT-CHAIR", 8, "kim");
    assertThat(stockCounts.compare(same.countId()).anyDifference()).isFalse();
    assertThat(stockCounts.get(same.countId()).status()).isEqualTo(Status.MATCHED);
  }

  @Test
  void undoAndLimits() {
    var c = stockCounts.create(List.of("CNT-LAMP"), "api");
    stockCounts.count(c.countId(), "CNT-LAMP", 1, "kim");
    stockCounts.uncount(c.countId(), "CNT-LAMP");
    assertThat(stockCounts.get(c.countId()).lines().get(0).counted()).isNull();
    assertThatThrownBy(() -> stockCounts.create(List.of("NOPE-SKU"), "api")).isNotNull();
    assertThat(stockCounts.latest(5)).extracting(StockCounts.Count::countId).contains(c.countId());
    stockCounts.notStarted(c.countId());
    assertThat(counts.findById(c.countId())).isEmpty();
  }
}
