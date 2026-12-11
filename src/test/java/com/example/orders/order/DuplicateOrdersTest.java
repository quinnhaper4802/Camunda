package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, DuplicateOrders.class})
class DuplicateOrdersTest {

  @Autowired private OrderService orders;
  @Autowired private DuplicateOrders duplicates;
  @Autowired private TestEntityManager db;
  private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  private int lines;

  private void order(String id, String email, double amount, String source, int minutesAgo, String... skus) {
    orders.register(id, null, source, email, "STANDARD", amount);
    db.flush();
    db.getEntityManager().createNativeQuery("update orders set created_at = ?1 where order_id = ?2")
        .setParameter(1, now.minus(minutesAgo, ChronoUnit.MINUTES)).setParameter(2, id).executeUpdate();
    for (String sku : skus) {
      db.getEntityManager().createNativeQuery("insert into stock_reservations (id, order_id, line_no, sku, quantity, status, updated_at) "
          + "values (" + (5000 + ++lines) + ", '" + id + "', " + lines + ", '" + sku + "', 1, 'RESERVED', now())").executeUpdate();
    }
    db.clear();
  }

  @Test
  void theSameCustomerAndAmountAFewMinutesApart() {
    order("ORD-A1", "sam@example.com", 40, "api", 30, "LAMP");
    order("ORD-A2", "SAM@example.com", 40.00, "dashboard", 27, "LAMP"); // 3 minutes later, other case in the address
    order("ORD-A3", "sam@example.com", 40, "api", 20, "LAMP");          // 7 minutes after that: same chain
    order("ORD-B1", "kim@example.com", 25, "api", 60, "LAMP");
    order("ORD-B2", "kim@example.com", 25, "api", 58, "CHAIR");         // same amount, other items
    order("ORD-C1", "lee@example.com", 25, "api", 300);
    order("ORD-C2", "lee@example.com", 25, "api", 200);                 // 100 minutes apart: not a duplicate
    order("ORD-D1", "dee@example.com", 25, "api", 10);
    order("ORD-D2", "dee@example.com", 26, "api", 9);                   // other amount
    order("ORD-S1", "sub@example.com", 25, "subscription", 5);
    order("ORD-S2", "sub@example.com", 25, "subscription", 4);          // subscriptions repeat on purpose

    var report = duplicates.find(7, 10, now);
    assertThat(report.groups()).hasSize(2);
    var sam = report.groups().get(0);
    assertThat(sam.orders()).extracting(DuplicateOrders.Order::orderId).containsExactly("ORD-A1", "ORD-A2", "ORD-A3");
    assertThat(sam.sameItems()).isTrue();
    assertThat(sam.spanSeconds()).isEqualTo(600);
    assertThat(report.groups().get(1).sameItems()).isFalse();
    assertThat(report.running()).isEqualTo(3); // the later orders of each group, all still running
    assertThat(report.ordersChecked()).isEqualTo(9);

    assertThat(duplicates.find(7, 2, now).groups()).extracting(g -> g.orders().size()).containsExactly(2); // only kim's, 2 minutes apart
    assertThat(duplicates.find(7, 120, now).groups()).hasSize(3); // lee's too
  }
}
