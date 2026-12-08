package com.example.orders.promotions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.order.OrderService;
import com.example.orders.promotions.PromotionService.CodeCheck;
import com.example.orders.promotions.PromotionService.Pricing;
import com.example.orders.promotions.PromotionService.Promotion;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Pricing rules, promo code checks and the idempotent price/release steps (H2). */
@DataJpaTest
@Import({OrderService.class, PromotionService.class})
class PromotionServiceTest {

  private static final Promotion VIP10 = new Promotion("VIP10", "PERCENT", BigDecimal.TEN, "VIP: 10% off");
  private static final Promotion BIG5 = new Promotion("BIG5", "PERCENT", BigDecimal.valueOf(5), "Big: 5% off");
  private static final Promotion BUNDLE15 = new Promotion("BUNDLE15", "FIXED", BigDecimal.valueOf(15), "Bundle: 15 off");

  @Autowired private PromotionService promotions;
  @Autowired private OrderService orders;

  @BeforeEach
  void codes() {
    promotions.save("WELCOME10", "10% off", "PERCENT", BigDecimal.TEN, BigDecimal.ZERO, null, null, true);
    promotions.save("SAVE20", "20 off from 100", "FIXED", BigDecimal.valueOf(20), BigDecimal.valueOf(100), null, null, true);
    promotions.save("ONCE30", "30% once", "PERCENT", BigDecimal.valueOf(30), BigDecimal.ZERO, null, 1, true);
    promotions.save("OLD", "expired", "PERCENT", BigDecimal.TEN, BigDecimal.ZERO, Instant.parse("2026-01-01T00:00:00Z"), null, true);
    promotions.save("OFF", "switched off", "PERCENT", BigDecimal.TEN, BigDecimal.ZERO, null, null, false);
  }

  @Test
  void bestPercentageWinsAndFixedAmountsAddUp() {
    Pricing p = PromotionService.calculate(new BigDecimal("600"), List.of(VIP10, BIG5, BUNDLE15), null);

    assertThat(p.discount()).isEqualByComparingTo("75.00"); // 10% of 600 + 15
    assertThat(p.total()).isEqualByComparingTo("525.00");
    assertThat(p.applied()).containsExactly("VIP: 10% off", "Bundle: 15 off");
    assertThat(p.promoCodeStatus()).isNull();
  }

  @Test
  void discountNeverExceedsTheOrderAmount() {
    Pricing p = PromotionService.calculate(new BigDecimal("10"), List.of(BUNDLE15), null);
    assertThat(p.discount()).isEqualByComparingTo("10.00");
    assertThat(p.total()).isEqualByComparingTo("0.00");
  }

  @Test
  void aCodeOnlyCountsIfItBeatsTheAutomaticPercentage() {
    CodeCheck welcome = promotions.check("welcome10", new BigDecimal("120"));
    Pricing tie = PromotionService.calculate(new BigDecimal("120"), List.of(VIP10), welcome);
    assertThat(tie.applied()).containsExactly("VIP: 10% off");
    assertThat(tie.promoCodeStatus()).startsWith("Not applied");

    CodeCheck once = promotions.check("ONCE30", new BigDecimal("120"));
    Pricing better = PromotionService.calculate(new BigDecimal("120"), List.of(VIP10), once);
    assertThat(better.promoCodeStatus()).isEqualTo(PromotionService.APPLIED);
    assertThat(better.total()).isEqualByComparingTo("84.00");
  }

  @Test
  void codeChecksExplainWhyACodeCantBeUsed() {
    assertThat(promotions.check(null, BigDecimal.TEN)).isNull();
    assertThat(promotions.check(" save20 ", new BigDecimal("150")).valid()).isTrue();
    assertThat(promotions.check("SAVE20", new BigDecimal("99")).reason()).isEqualTo("Needs an order of at least 100 EUR");
    assertThat(promotions.check("NOPE", BigDecimal.TEN).reason()).isEqualTo("Unknown promo code");
    assertThat(promotions.check("OLD", BigDecimal.TEN).reason()).startsWith("This promo code expired on 1 Jan 2026");
    assertThat(promotions.check("OFF", BigDecimal.TEN).reason()).isEqualTo("This promo code is no longer active");
  }

  @Test
  void pricingAnOrderUsesTheCodeOnceEvenWhenRetried() {
    orders.register("ORD-1", 1L, "api", "ana@example.com", "STANDARD", 200.0);

    Pricing first = promotions.price("ORD-1", "once30", List.of());
    Pricing retry = promotions.price("ORD-1", "once30", List.of());

    assertThat(first.total()).isEqualByComparingTo("140.00");
    assertThat(retry.total()).isEqualByComparingTo("140.00");
    assertThat(retry.applied()).containsExactly("ONCE30: 30% once");
    assertThat(promotions.code("ONCE30").redemptions()).isEqualTo(1);
    assertThat(promotions.code("ONCE30").status()).isEqualTo("USED_UP");
    assertThat(orders.get("ORD-1").getAmountToPay()).isEqualByComparingTo("140.00");
    assertThat(orders.get("ORD-1").getPromoCodeStatus()).isEqualTo(PromotionService.APPLIED);

    // a second order can't use it any more: priced without the code
    orders.register("ORD-2", 2L, "api", "bo@example.com", "STANDARD", 200.0);
    Pricing second = promotions.price("ORD-2", "ONCE30", List.of());
    assertThat(second.total()).isEqualByComparingTo("200.00");
    assertThat(second.promoCodeStatus()).isEqualTo("This promo code has been used up");
  }

  @Test
  void releasingGivesTheUseBackOnce() {
    orders.register("ORD-3", 3L, "api", "ana@example.com", "STANDARD", 50.0);
    promotions.price("ORD-3", "ONCE30", List.of());
    assertThat(promotions.code("ONCE30").redemptions()).isEqualTo(1);

    assertThat(promotions.release("ORD-3")).isTrue();
    assertThat(promotions.release("ORD-3")).isFalse(); // compensation may run again
    assertThat(promotions.release("ORD-UNKNOWN")).isFalse();
    assertThat(promotions.code("ONCE30").redemptions()).isZero();
    assertThat(promotions.code("ONCE30").status()).isEqualTo("ACTIVE");
  }

  @Test
  void dmnResultIsConverted() {
    assertThat(PromotionService.fromDecision(null)).isEmpty();
    assertThat(PromotionService.fromDecision(List.of(
        Map.of("promotionId", "VIP10", "type", "PERCENT", "value", 10, "label", "VIP: 10% off"))))
        .containsExactly(VIP10);
  }

  @Test
  void savingKeepsTheUsesAndUnknownCodesAre404() {
    orders.register("ORD-4", 4L, "api", "ana@example.com", "STANDARD", 150.0);
    promotions.price("ORD-4", "SAVE20", List.of());
    promotions.save("save20", "now 25 off", "FIXED", BigDecimal.valueOf(25), BigDecimal.valueOf(100), null, null, true);

    assertThat(promotions.code("SAVE20").redemptions()).isEqualTo(1);
    assertThat(promotions.code("SAVE20").value()).isEqualByComparingTo("25.00");
    assertThatThrownBy(() -> promotions.code("NOPE")).isInstanceOf(PromoCodeNotFoundException.class);
  }
}
