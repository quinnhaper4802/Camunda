package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.order.SalesReport.Day;
import com.example.orders.order.SalesReport.Group;
import com.example.orders.order.SalesReport.Report;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, SalesReportTest.Fixed.class})
class SalesReportTest {

  @TestConfiguration
  static class Fixed {
    @Bean
    SalesReport sales() {
      return new SalesReport(java.time.Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC));
    }
  }

  @Autowired private OrderService orders;
  @Autowired private SalesReport sales;
  @Autowired private TestEntityManager db;

  private void order(String id, String email, String tier, String country, double amount, String status, String createdAt) {
    orders.register(id, 1L, "api", email, tier, amount);
    if (country != null) {
      orders.recordShippingRequest(id, country, false);
    }
    db.flush();
    db.getEntityManager().createNativeQuery("update orders set status = '" + status + "', created_at = timestamp with time zone '"
        + createdAt + "+00' where order_id = '" + id + "'").executeUpdate();
    db.clear(); // or the loaded order would write its old values back
  }

  @BeforeEach
  void orders() {
    order("ORD-1", "Ana@example.com", "VIP", "DE", 100, "COMPLETED", "2026-12-09 23:30:00");
    order("ORD-2", "ana@example.com", "VIP", "AT", 50, "COMPLETED", "2026-12-10 08:00:00");
    order("ORD-3", "ben@example.com", "STANDARD", null, 70, "PAID", "2026-12-10 09:00:00");
    order("ORD-4", "ben@example.com", "STANDARD", "DE", 30, "REJECTED", "2026-12-08 09:00:00");
    order("ORD-5", "cia@example.com", "STANDARD", "DE", 10, "COMPLETED", "2026-12-06 09:00:00");
    order("ORD-6", "cia@example.com", "STANDARD", "DE", 99, "COMPLETED", "2026-12-01 09:00:00"); // too old for both
    orders.recordPricing("ORD-1", new BigDecimal("10"), new BigDecimal("90"), null, null, "10% off");
    db.flush();
    db.getEntityManager().createNativeQuery("insert into returns (return_id, order_id, reason, status, refund_amount, restocked, "
        + "created_at, updated_at, version) values ('RET-1', 'ORD-1', 'OTHER', 'REFUNDED', 20, false, now(), now(), 0), "
        + "('RET-2', 'ORD-2', 'OTHER', 'REQUESTED', 5, false, now(), now(), 0)").executeUpdate();
    db.clear();
  }

  @Test
  void everyDayIsThereAndMoneyCountsWhenCompleted() {
    Report r = sales.report(3, ZoneOffset.UTC);
    assertThat(r.days()).containsExactly(
        new Day(LocalDate.of(2026, 12, 8), 1, 0, new BigDecimal("0.00")),
        new Day(LocalDate.of(2026, 12, 9), 1, 1, new BigDecimal("90.00")),
        new Day(LocalDate.of(2026, 12, 10), 2, 1, new BigDecimal("50.00")));
    assertThat(r.now().orders()).isEqualTo(4);
    assertThat(r.now().completed()).isEqualTo(2);
    assertThat(r.now().running()).isOne();
    assertThat(r.now().failed()).isOne();
    assertThat(r.now().revenue()).isEqualByComparingTo("140");
    assertThat(r.now().discounts()).isEqualByComparingTo("10");
    assertThat(r.now().refunded()).as("only the accepted return").isEqualByComparingTo("20");
    assertThat(r.now().average()).isEqualByComparingTo("70");
    assertThat(r.before().orders()).isOne();
    assertThat(r.before().revenue()).isEqualByComparingTo("10");
  }

  @Test
  void aDayBeginsInTheReadersTimeZone() {
    Report r = sales.report(1, ZoneId.of("Europe/Berlin")); // 23:30 UTC is already the 10th there
    assertThat(r.days()).singleElement().extracting(Day::orders).isEqualTo(3L);
    assertThat(sales.report(1, ZoneOffset.UTC).now().orders()).isEqualTo(2);
  }

  @Test
  void groupsHaveTheMostRevenueFirst() {
    Report r = sales.report(3, ZoneOffset.UTC);
    assertThat(r.tiers()).extracting(Group::name).containsExactly("VIP", "STANDARD");
    assertThat(r.countries()).extracting(Group::name).containsExactly("DE", "AT", "not given");
    assertThat(r.customers()).as("one customer, whatever the case; nobody without revenue")
        .containsExactly(new Group("ana@example.com", 2, 2, new BigDecimal("140.00")));
  }

  @Test
  void withoutOrdersTheReportIsEmptyButComplete() {
    db.getEntityManager().createNativeQuery("delete from orders").executeUpdate();
    Report r = sales.report(7, ZoneOffset.UTC);
    assertThat(r.days()).hasSize(7);
    assertThat(r.now().average()).isNull();
    assertThat(r.customers()).isEmpty();
  }
}
