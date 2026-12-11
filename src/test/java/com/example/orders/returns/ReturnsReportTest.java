package com.example.orders.returns;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnsReport.Product;
import com.example.orders.returns.ReturnsReport.Reason;
import com.example.orders.returns.ReturnsReport.Report;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, ReturnsReport.class})
class ReturnsReportTest {

  @Autowired private OrderService orders;
  @Autowired private ReturnsReport report;
  @Autowired private TestEntityManager db;

  private void sql(String text) {
    db.flush();
    db.getEntityManager().createNativeQuery(text).executeUpdate();
    db.clear();
  }

  private int lines;

  private void delivered(String id, int daysAgo, Object... skuAndQuantity) {
    orders.register(id, 1L, "api", "ana@example.com", "VIP", 50.0);
    sql("update orders set status = 'COMPLETED', completed_at = dateadd('DAY', -" + daysAgo + ", now()) where order_id = '" + id + "'");
    for (int i = 0; i < skuAndQuantity.length; i += 2) {
      sql("insert into stock_reservations (id, order_id, line_no, sku, quantity, status, updated_at) values (" + (1000 + ++lines) + ", '" + id + "', "
          + (i + 1) + ", '" + skuAndQuantity[i] + "', " + skuAndQuantity[i + 1] + ", 'COMMITTED', now())");
    }
  }

  private void back(String orderId, String reason, String status, String condition, Integer money, int seconds) {
    sql("insert into returns (return_id, order_id, reason, status, item_condition, refund_amount, restocked, created_at, updated_at, version) "
        + "values ('RET-" + orderId + reason + "', '" + orderId + "', '" + reason + "', '" + status + "', "
        + (condition == null ? "null" : "'" + condition + "'") + ", " + money + ", " + "AS_NEW".equals(condition)
        + ", dateadd('SECOND', -" + seconds + ", now()), now(), 0)");
  }

  @BeforeEach
  void orders() {
    delivered("ORD-1", 1, "A", 3, "B", 1);
    delivered("ORD-2", 2, "A", 1);
    delivered("ORD-3", 3, "B", 4);
    delivered("ORD-4", 3, "B", 5);
    delivered("ORD-9", 20, "A", 9);
    orders.register("ORD-8", 1L, "api", "ana@example.com", "VIP", 50.0); // never delivered
    back("ORD-1", "DAMAGED", "REFUNDED", "DAMAGED", 50, 100);
    back("ORD-2", "CHANGED_MIND", "REFUNDED", "AS_NEW", 20, 300);
    back("ORD-3", "DAMAGED", "REJECTED", "USED", null, 500);
    back("ORD-4", "DAMAGED", "EXPIRED", null, null, 900);
    back("ORD-9", "OTHER", "REFUNDED", "AS_NEW", 9, 5);
  }

  @Test
  void theRateComparesTheSameOrders() {
    Report r = report.report(10, 10);
    assertThat(r.delivered()).isEqualTo(4);
    assertThat(r.returns()).isEqualTo(4);
    assertThat(r.refunded()).isEqualTo(2);
    assertThat(r.rate()).isEqualTo(50.0);
    assertThat(r.money()).isEqualByComparingTo("70");
    assertThat(r.restocked()).isOne();
    assertThat(r.conditions()).isEqualTo(Map.of("DAMAGED", 1L, "AS_NEW", 1L, "USED", 1L));
    assertThat(r.medianSeconds()).as("only inspected returns").isBetween(298L, 302L);
    assertThat(report.report(30, 10).delivered()).isEqualTo(5);
  }

  @Test
  void reasonsSayWhatBecameOfTheReturns() {
    assertThat(report.report(10, 10).reasons()).containsExactly(
        new Reason("DAMAGED", 3, 1, 1, 1, 0, new BigDecimal("50.00")),
        new Reason("CHANGED_MIND", 1, 1, 0, 0, 0, new BigDecimal("20.00")));
  }

  @Test
  void onlyRefundedReturnsCountAgainstAProduct() {
    Report r = report.report(10, 10);
    assertThat(r.products()).containsExactly(new Product("A", "A", 4, 4, 100.0, "DAMAGED"),
        new Product("B", "B", 10, 1, 10.0, "DAMAGED"));
    assertThat(report.report(10, 1).products()).hasSize(1);
  }

  @Test
  void withoutDeliveriesThereIsNoRate() {
    sql("delete from returns");
    sql("update orders set completed_at = null");
    Report r = report.report(10, 10);
    assertThat(r.rate()).isNull();
    assertThat(r.medianSeconds()).isNull();
    assertThat(r.products()).isEmpty();
  }
}
