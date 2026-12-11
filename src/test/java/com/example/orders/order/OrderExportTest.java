package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.order.OrderExport.Filter;
import com.example.orders.order.OrderExport.Group;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

/** The CSV export against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, OrderExport.class})
class OrderExportTest {

  private static final ZoneId UTC = ZoneId.of("UTC");

  @Autowired private OrderService service;
  @Autowired private OrderExport export;
  @Autowired private TestEntityManager db;

  @BeforeEach
  void orders() {
    service.register("ORD-1", 1L, "api", "ana@example.com", "VIP", 10.0);
    service.register("ORD-2", 2L, "webhook", "=1+1,\"x\"@example.com", "STANDARD", 20.5);
    service.register("ORD-3", 3L, "api", "a_b@example.com", "STANDARD", 30.0);
    service.recordPayment("ORD-1", "TX-1");
    service.recordNotification("ORD-3", "ORDER_COMPLETED", null);
    service.recordBackorder("ORD-2", List.of("SKU-9"), Duration.ofDays(1));
    db.flush();
    db.clear();
  }

  private static Filter filter(Group group, String text) {
    return new Filter(group, text, Instant.EPOCH, Instant.now().plusSeconds(60));
  }

  private List<String> lines(Filter f) throws Exception {
    StringWriter out = new StringWriter();
    int rows = export.write(f, UTC, out);
    List<String> lines = List.of(out.toString().split("\r\n"));
    assertThat(lines).hasSize(rows + 1);
    assertThat(export.count(f)).isEqualTo(rows);
    return lines.subList(1, lines.size());
  }

  private List<String> ids(Filter f) throws Exception {
    return lines(f).stream().map(l -> l.substring(0, l.indexOf(','))).sorted().toList();
  }

  @Test
  void theGroupsAreTheOnesOfTheOrderList() throws Exception {
    assertThat(ids(filter(Group.ALL, ""))).containsExactly("ORD-1", "ORD-2", "ORD-3");
    assertThat(ids(filter(Group.RUNNING, null))).containsExactly("ORD-1", "ORD-2");
    assertThat(ids(filter(Group.COMPLETED, ""))).containsExactly("ORD-3");
    assertThat(ids(filter(Group.FAILED, ""))).isEmpty();
    assertThat(ids(filter(Group.BACKORDER, ""))).containsExactly("ORD-2");
  }

  @Test
  void theTextIsFoundInTheIdCustomerSourceOrStatus() throws Exception {
    assertThat(ids(filter(Group.ALL, " ANA@ "))).containsExactly("ORD-1");
    assertThat(ids(filter(Group.ALL, "webhook"))).containsExactly("ORD-2");
    assertThat(ids(filter(Group.ALL, "ord-3"))).containsExactly("ORD-3");
    assertThat(ids(filter(Group.ALL, "paid"))).containsExactly("ORD-1");
    // _ and % are characters to find, not wildcards
    assertThat(ids(filter(Group.ALL, "a_b"))).containsExactly("ORD-3");
    assertThat(ids(filter(Group.ALL, "%"))).isEmpty();
  }

  @Test
  void theDaysLimitTheOrders() throws Exception {
    Instant now = Instant.now();
    assertThat(ids(new Filter(Group.ALL, "", Instant.EPOCH, now.minusSeconds(3600)))).isEmpty();
    assertThat(ids(new Filter(Group.ALL, "", now.plusSeconds(60), now.plusSeconds(120)))).isEmpty();
  }

  @Test
  void textThatLooksLikeAFormulaStaysText() throws Exception {
    assertThat(lines(filter(Group.BACKORDER, "")).get(0))
        .contains(",\"'=1+1,\"\"x\"\"@example.com\",STANDARD,20.50,");
    assertThat(OrderExport.cell(null)).isEmpty();
    assertThat(OrderExport.cell(new BigDecimal("-5.00"))).isEqualTo("-5.00");
    assertThat(OrderExport.cell("+1")).isEqualTo("'+1");
    assertThat(OrderExport.cell("two\nlines")).isEqualTo("\"two\nlines\"");
  }
}
