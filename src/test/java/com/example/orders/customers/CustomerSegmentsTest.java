package com.example.orders.customers;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.customers.CustomerSegments.Segment;
import com.example.orders.order.OrderService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, CustomerSegments.class})
class CustomerSegmentsTest {

  @Autowired private OrderService orders;
  @Autowired private CustomerSegments segments;
  @Autowired private TestEntityManager db;
  private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  private int n;

  private void bought(String email, double amount, int daysAgo, String status) {
    String id = "ORD-" + ++n;
    orders.register(id, null, "api", email, "STANDARD", amount);
    db.flush();
    db.getEntityManager().createNativeQuery("update orders set created_at = ?1, status = ?2 where order_id = ?3")
        .setParameter(1, now.minus(daysAgo, ChronoUnit.DAYS).minusSeconds(n)).setParameter(2, status).setParameter(3, id).executeUpdate();
    db.clear();
  }

  private void bought(String email, double amount, int... daysAgo) {
    for (int d : daysAgo) bought(email, amount, d, "COMPLETED");
  }

  @Test
  void scoresAreFifthsOfTheCustomers() {
    double[] five = {1, 2, 3, 4, 5};
    assertThat(CustomerSegments.score(five, 1)).isEqualTo(1);
    assertThat(CustomerSegments.score(five, 3)).isEqualTo(3);
    assertThat(CustomerSegments.score(five, 5)).isEqualTo(5);
    assertThat(CustomerSegments.score(new double[] {1, 1, 1, 1, 2}, 1)).as("ties share the low score").isEqualTo(1);
    assertThat(CustomerSegments.score(new double[] {1, 1, 1, 1, 2}, 2)).isEqualTo(5);
    assertThat(CustomerSegments.score(new double[0], 7)).isEqualTo(1);
  }

  @Test
  void theFirstSegmentThatFitsWins() {
    assertThat(Segment.of(5, 5, 5, 9)).isEqualTo(Segment.CHAMPIONS);
    assertThat(Segment.of(3, 4, 2, 4)).isEqualTo(Segment.LOYAL);
    assertThat(Segment.of(5, 1, 1, 1)).isEqualTo(Segment.NEW);
    assertThat(Segment.of(4, 3, 3, 2)).isEqualTo(Segment.PROMISING);
    assertThat(Segment.of(1, 4, 5, 6)).isEqualTo(Segment.AT_RISK);
    assertThat(Segment.of(1, 1, 1, 1)).isEqualTo(Segment.LOST);
    assertThat(Segment.of(3, 2, 2, 1)).isEqualTo(Segment.NEEDS_ATTENTION);
  }

  @Test
  void sortsCustomersByWhenHowOftenAndHowMuch() {
    bought("champ@example.com", 100, 1, 3, 5, 8, 12);       // lately, often, the most
    bought("Champ@Example.com", 100, 2);                     // same customer, other case
    bought("old@example.com", 90, 200, 210, 220, 230);       // often and much, long ago
    bought("new@example.com", 20, 0);                        // once, today
    bought("gone@example.com", 10, 300);                     // once, long ago
    bought("mid1@example.com", 30, 60);
    bought("mid2@example.com", 30, 90);
    bought("fail@example.com", 50, 3, "PAYMENT_FAILED");     // ordered, never bought
    bought("ancient@example.com", 50, 500);                  // before the period

    var report = segments.report(365, 10, now);
    Map<Segment, java.util.List<String>> by = report.segments().stream().collect(Collectors.toMap(
        CustomerSegments.Group::segment, g -> g.members().stream().map(CustomerSegments.Member::email).toList()));
    assertThat(report.customers()).isEqualTo(6);
    assertThat(report.noPurchase()).isEqualTo(1);
    assertThat(by.get(Segment.CHAMPIONS)).containsExactly("champ@example.com");
    assertThat(by.get(Segment.AT_RISK)).containsExactly("old@example.com");
    assertThat(by.get(Segment.NEW)).containsExactly("new@example.com");
    assertThat(by.get(Segment.LOST)).contains("gone@example.com");
    var champ = report.segments().get(0).members().get(0);
    assertThat(champ.orders()).isEqualTo(6);
    assertThat(champ.spent()).isEqualByComparingTo("600");
    assertThat(champ.daysSince()).isEqualTo(1);
    assertThat(report.spent()).isEqualByComparingTo("1050");
    assertThat(report.segments().stream().mapToInt(CustomerSegments.Group::customers).sum()).isEqualTo(6);
    assertThat(segments.report(365, 0, now).segments()).allSatisfy(g -> assertThat(g.members()).isEmpty());
  }
}
