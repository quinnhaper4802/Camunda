package com.example.orders.workers;

import com.example.orders.promotions.PromotionService;
import com.example.orders.promotions.PromotionService.Pricing;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * "Price order" (price-order) and its compensation handler "Release promo code"
 * (release-promo-code).
 *
 * <p>The automatic promotions were already decided by the DMN business rule task before this
 * step ("autoPromotions"); this worker adds the customer's promo code and stores the price.
 * If the order fails or is cancelled later, the compensation throw events run
 * "Release promo code", so a limited code isn't lost on an order that never happened.
 */
@Component
public class PricingWorker {

  private final PromotionService promotions;

  public PricingWorker(PromotionService promotions) {
    this.promotions = promotions;
  }

  @JobWorker(type = "price-order")
  public Map<String, Object> priceOrder(
      @Variable("orderId") String orderId,
      @Variable(name = "promoCode", optional = true) String promoCode,
      @Variable(name = "autoPromotions", optional = true) List<Map<String, Object>> autoPromotions) {

    Pricing pricing = promotions.price(orderId, promoCode, PromotionService.fromDecision(autoPromotions));

    Map<String, Object> summary = new HashMap<>();
    summary.put("subtotal", pricing.subtotal());
    summary.put("discount", pricing.discount());
    summary.put("total", pricing.total());
    summary.put("applied", pricing.applied());
    summary.put("promoCode", pricing.promoCode());
    summary.put("promoCodeStatus", pricing.promoCodeStatus());

    Map<String, Object> result = new HashMap<>();
    result.put("discount", pricing.discount());
    result.put("total", pricing.total()); // charge-card and the USD conversion use this
    result.put("pricing", summary);
    return result;
  }

  @JobWorker(type = "release-promo-code")
  public Map<String, Object> releasePromoCode(@Variable("orderId") String orderId) {
    return Map.of("promoCodeReleased", promotions.release(orderId));
  }
}
