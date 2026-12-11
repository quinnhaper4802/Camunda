package com.example.orders.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.config.AppProperties;
import com.example.orders.order.FraudCheck;
import com.example.orders.order.OrderService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** The three fraud checks against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, FraudService.class, Blocklist.class, FraudServiceTest.Config.class})
class FraudServiceTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      // Blocklist "blocked.test"; 2 other orders within 10 minutes are a red flag
      return new AppProperties(null, null, null, null, null, null, null, null,
          new AppProperties.Fraud(List.of("blocked.test", " Shady.Example "), 2, Duration.ofMinutes(10)));
    }
  }

  @Autowired private FraudService fraud;
  @Autowired private OrderService orders;

  private void order(String orderId, String email) {
    orders.register(orderId, null, "api", email, "STANDARD", 100.0);
  }

  @Test
  void blocklistedDomainBlocksAndDisposableMailboxIsARedFlag() {
    order("ORD-E1", "sam@BLOCKED.test");
    order("ORD-E2", "sam@shady.example");
    order("ORD-E3", "sam@mailinator.com");
    order("ORD-E4", "anna@example.com");

    assertThat(fraud.checkEmail("ORD-E1", "sam@BLOCKED.test"))
        .isEqualTo(new FraudCheck("EMAIL", true, true, "Blocked e-mail domain blocked.test"));
    assertThat(fraud.checkEmail("ORD-E2", "sam@shady.example").blocked()).isTrue(); // trimmed, any case
    FraudCheck disposable = fraud.checkEmail("ORD-E3", "sam@mailinator.com");
    assertThat(disposable.flagged()).isTrue();
    assertThat(disposable.blocked()).isFalse();
    assertThat(fraud.checkEmail("ORD-E4", "anna@example.com").flagged()).isFalse();

    assertThat(orders.get("ORD-E3").getFraudChecks()).containsExactly(disposable); // recorded on the order
  }

  @Test
  void manyRecentOrdersFromTheSameAddressAreARedFlag() {
    order("ORD-V1", "fast@example.com");
    assertThat(fraud.checkVelocity("ORD-V1", "fast@example.com").flagged()).isFalse(); // itself doesn't count

    order("ORD-V2", "FAST@example.com"); // same address, other case
    order("ORD-V3", "fast@example.com");
    order("ORD-V4", "other@example.com");
    FraudCheck result = fraud.checkVelocity("ORD-V3", "fast@example.com");
    assertThat(result.flagged()).isTrue();
    assertThat(result.reason()).isEqualTo("2 other orders from this address in the last 10 min");
    assertThat(fraud.checkVelocity("ORD-V4", "other@example.com").flagged()).isFalse();
  }

  @Test
  void giftCardUsedByAnotherCustomerIsARedFlag() {
    order("ORD-G1", "owner@example.com");
    orders.recordGiftCard("ORD-G1", "GC-AAAA-BBBB", new java.math.BigDecimal("20.00"), false);
    order("ORD-G2", "Owner@example.com");
    order("ORD-G3", "someone@example.com");

    assertThat(fraud.checkGiftCard("ORD-G2", "Owner@example.com", "GC-AAAA-BBBB").flagged()).isFalse();
    FraudCheck other = fraud.checkGiftCard("ORD-G3", "someone@example.com", "GC-AAAA-BBBB");
    assertThat(other.flagged()).isTrue();
    assertThat(other.reason()).isEqualTo("Gift card GC-AAAA-BBBB already used by 1 other customer");
  }

  @Test
  void domainIsTheEndOfTheAddress() {
    assertThat(FraudService.domainOf("a@b@Example.COM ")).isEqualTo("example.com");
    assertThat(FraudService.domainOf("no-at-sign")).isEmpty();
    assertThat(FraudService.domainOf(null)).isEmpty();
  }
}
