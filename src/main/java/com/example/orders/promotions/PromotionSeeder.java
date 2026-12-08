package com.example.orders.promotions;

import java.math.BigDecimal;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Creates demo promo codes on first start. Existing codes are never touched. */
@Component
public class PromotionSeeder implements ApplicationRunner {

  private static final Logger LOG = LoggerFactory.getLogger(PromotionSeeder.class);

  private final PromoCodeRepository codes;
  private final PromotionService promotions;

  public PromotionSeeder(PromoCodeRepository codes, PromotionService promotions) {
    this.codes = codes;
    this.promotions = promotions;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (codes.count() > 0) {
      return;
    }
    promotions.save("WELCOME10", "10% off your order", PromotionService.PERCENT,
        BigDecimal.valueOf(10), BigDecimal.ZERO, null, null, true);
    promotions.save("SAVE20", "20 EUR off orders from 100 EUR", PromotionService.FIXED,
        BigDecimal.valueOf(20), BigDecimal.valueOf(100), null, null, true);
    promotions.save("FLASH30", "Flash sale: 30% off (first 3 orders)", PromotionService.PERCENT,
        BigDecimal.valueOf(30), BigDecimal.ZERO, null, 3, true);
    promotions.save("SUMMER15", "Summer sale: 15% off (ended)", PromotionService.PERCENT,
        BigDecimal.valueOf(15), BigDecimal.ZERO, Instant.parse("2026-08-31T23:59:59Z"), null, true);
    LOG.info("Created {} demo promo codes", codes.count());
  }
}
