package com.example.orders.promotions;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Promo codes and the pricing rules.
 *
 * <p>Automatic promotions come from the DMN table {@code order-promotions}; the customer may add
 * one promo code. How they combine:
 * <ul>
 *   <li>percentages don't stack: the single best percentage applies</li>
 *   <li>fixed amounts add up</li>
 *   <li>the discount never exceeds the order amount</li>
 * </ul>
 * A code is only used up (redeemed) if it actually lowers the price.
 */
@Service
public class PromotionService {

  public static final String PERCENT = "PERCENT";
  public static final String FIXED = "FIXED";
  /** promoCodeStatus when the code lowered the price. */
  public static final String APPLIED = "APPLIED";

  private static final Logger LOG = LoggerFactory.getLogger(PromotionService.class);
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
      .withZone(ZoneOffset.UTC);

  private final PromoCodeRepository codes;
  private final PromoRedemptionRepository redemptions;
  private final OrderService orders;

  public PromotionService(PromoCodeRepository codes, PromoRedemptionRepository redemptions, OrderService orders) {
    this.codes = codes;
    this.redemptions = redemptions;
    this.orders = orders;
  }

  /** One discount: from the DMN table (e.g. VIP10) or a promo code. */
  public record Promotion(String promotionId, String type, BigDecimal value, String label) {}

  /** Whether a promo code can be used for an order of this amount, and why not. */
  public record CodeCheck(String code, boolean valid, String reason, Promotion promotion) {}

  /** The price of an order. promoCodeStatus: null (no code), APPLIED, or why the code didn't apply. */
  public record Pricing(BigDecimal subtotal, BigDecimal discount, BigDecimal total, List<String> applied,
      String promoCode, String promoCodeStatus) {}

  /** A promo code as shown in the API and dashboard. status: ACTIVE, INACTIVE, EXPIRED or USED_UP. */
  public record PromoCodeView(String code, String description, String type, BigDecimal value,
      BigDecimal minOrderAmount, Instant validUntil, Integer maxRedemptions, int redemptions,
      boolean active, String status) {}

  // ---------- Pricing ----------

  /** Combines automatic promotions and a checked promo code into a price (no database access). */
  public static Pricing calculate(BigDecimal subtotal, List<Promotion> automatic, CodeCheck code) {
    BigDecimal amount = subtotal.setScale(2, RoundingMode.HALF_UP);
    List<Promotion> candidates = new ArrayList<>(automatic == null ? List.of() : automatic);
    if (code != null && code.valid()) {
      candidates.add(code.promotion());
    }

    Optional<Promotion> bestPercent = candidates.stream()
        .filter(p -> PERCENT.equals(p.type()))
        .max(Comparator.comparing(Promotion::value)); // ties: the first one (automatic before code)
    List<Promotion> fixed = candidates.stream().filter(p -> FIXED.equals(p.type())).toList();

    List<Promotion> applied = new ArrayList<>();
    bestPercent.ifPresent(applied::add);
    applied.addAll(fixed);

    BigDecimal discount = bestPercent
        .map(p -> amount.multiply(p.value()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP))
        .orElse(BigDecimal.ZERO);
    for (Promotion p : fixed) {
      discount = discount.add(p.value());
    }
    discount = discount.min(amount).setScale(2, RoundingMode.HALF_UP);

    String status = null;
    if (code != null) {
      if (!code.valid()) {
        status = code.reason();
      } else if (applied.contains(code.promotion())) {
        status = APPLIED;
      } else {
        status = "Not applied: an equal or better discount already applies ("
            + bestPercent.map(Promotion::label).orElse("") + ")";
      }
    }
    return new Pricing(amount, discount, amount.subtract(discount),
        applied.stream().map(Promotion::label).toList(), code == null ? null : code.code(), status);
  }

  /** A price preview for the order form (nothing is stored or used up). */
  @Transactional(readOnly = true)
  public Pricing quote(BigDecimal subtotal, List<Promotion> automatic, String code) {
    return calculate(subtotal, automatic, check(code, subtotal));
  }

  /**
   * The "Price order" step: prices the order once, uses up the promo code if it applied and
   * stores the result on the order. A retried job gets the stored price and uses nothing twice.
   */
  @Transactional
  public Pricing price(String orderId, String code, List<Promotion> automatic) {
    OrderEntity order = orders.getForUpdate(orderId);
    if (order.getTotal() != null) {
      return stored(order);
    }
    String normalized = normalize(code);
    PromoCodeEntity promo = normalized == null ? null : codes.findForUpdate(normalized).orElse(null);
    CodeCheck check = normalized == null ? null : check(normalized, promo, order.getAmount());
    Pricing pricing = calculate(order.getAmount(), automatic, check);

    if (APPLIED.equals(pricing.promoCodeStatus()) && redemptions.findById(orderId).isEmpty()) {
      promo.setRedemptions(promo.getRedemptions() + 1);
      redemptions.save(new PromoRedemptionEntity(orderId, promo.getCode()));
    }
    orders.recordPricing(orderId, pricing.discount(), pricing.total(), pricing.promoCode(),
        pricing.promoCodeStatus(), String.join("\n", pricing.applied()));
    LOG.info("[pricing] order={} subtotal={} discount={} total={} code={} ({})", orderId,
        pricing.subtotal(), pricing.discount(), pricing.total(), pricing.promoCode(), pricing.promoCodeStatus());
    return pricing;
  }

  /** Compensation: the order didn't go through, so its promo code use is given back. Idempotent. */
  @Transactional
  public boolean release(String orderId) {
    PromoRedemptionEntity redemption = redemptions.findForUpdate(orderId).orElse(null);
    if (redemption == null || PromoRedemptionEntity.RELEASED.equals(redemption.getStatus())) {
      return false;
    }
    codes.findForUpdate(redemption.getCode())
        .ifPresent(c -> c.setRedemptions(Math.max(0, c.getRedemptions() - 1)));
    redemption.setStatus(PromoRedemptionEntity.RELEASED);
    LOG.info("[pricing] order={} gave promo code {} back", orderId, redemption.getCode());
    return true;
  }

  /**
   * Checks a code for an order amount without using it.
   *
   * @return null if no code was entered
   */
  @Transactional(readOnly = true)
  public CodeCheck check(String code, BigDecimal orderAmount) {
    String normalized = normalize(code);
    if (normalized == null) {
      return null;
    }
    return check(normalized, codes.findById(normalized).orElse(null), orderAmount);
  }

  private static CodeCheck check(String code, PromoCodeEntity promo, BigDecimal orderAmount) {
    String reason = null;
    if (promo == null) {
      reason = "Unknown promo code";
    } else if (!promo.isActive()) {
      reason = "This promo code is no longer active";
    } else if (promo.getValidUntil() != null && Instant.now().isAfter(promo.getValidUntil())) {
      reason = "This promo code expired on " + DAY.format(promo.getValidUntil());
    } else if (orderAmount.compareTo(promo.getMinOrderAmount()) < 0) {
      reason = "Needs an order of at least " + promo.getMinOrderAmount().stripTrailingZeros().toPlainString() + " EUR";
    } else if (promo.getMaxRedemptions() != null && promo.getRedemptions() >= promo.getMaxRedemptions()) {
      reason = "This promo code has been used up";
    }
    if (reason != null) {
      return new CodeCheck(code, false, reason, null);
    }
    return new CodeCheck(code, true, null,
        new Promotion(code, promo.getType(), promo.getValue(), code + ": " + promo.getDescription()));
  }

  private static Pricing stored(OrderEntity order) {
    List<String> applied = order.getPromotions() == null || order.getPromotions().isBlank()
        ? List.of() : List.of(order.getPromotions().split("\n"));
    return new Pricing(order.getAmount(), order.getDiscount(), order.getTotal(), applied,
        order.getPromoCode(), order.getPromoCodeStatus());
  }

  /** Converts the order-promotions DMN result (a list of contexts, or null if no rule matched). */
  public static List<Promotion> fromDecision(List<? extends java.util.Map<String, ?>> result) {
    if (result == null) {
      return List.of();
    }
    return result.stream()
        .map(m -> new Promotion(String.valueOf(m.get("promotionId")), String.valueOf(m.get("type")),
            new BigDecimal(String.valueOf(m.get("value"))), String.valueOf(m.get("label"))))
        .toList();
  }

  static String normalize(String code) {
    return code == null || code.isBlank() ? null : code.trim().toUpperCase(Locale.ROOT);
  }

  // ---------- Managing codes ----------

  @Transactional(readOnly = true)
  public List<PromoCodeView> codes() {
    return codes.findAllByOrderByCodeAsc().stream().map(PromotionService::view).toList();
  }

  @Transactional(readOnly = true)
  public PromoCodeView code(String code) {
    String normalized = normalize(code);
    return codes.findById(normalized == null ? "" : normalized).map(PromotionService::view)
        .orElseThrow(() -> new PromoCodeNotFoundException(code));
  }

  /** Creates or updates a code. The number of uses so far is kept. */
  @Transactional
  public PromoCodeView save(String code, String description, String type, BigDecimal value,
      BigDecimal minOrderAmount, Instant validUntil, Integer maxRedemptions, boolean active) {
    String normalized = normalize(code);
    PromoCodeEntity existing = codes.findForUpdate(normalized).orElse(null);
    PromoCodeEntity promo = existing != null ? existing : new PromoCodeEntity(normalized);
    promo.update(description, type, value.setScale(2, RoundingMode.HALF_UP),
        (minOrderAmount == null ? BigDecimal.ZERO : minOrderAmount).setScale(2, RoundingMode.HALF_UP),
        validUntil, maxRedemptions, active);
    if (existing == null) {
      promo = codes.save(promo);
    }
    LOG.info("[promotions] saved {} {} {} active={}", normalized, type, value, active);
    return view(promo);
  }

  private static PromoCodeView view(PromoCodeEntity c) {
    String status;
    if (!c.isActive()) status = "INACTIVE";
    else if (c.getValidUntil() != null && Instant.now().isAfter(c.getValidUntil())) status = "EXPIRED";
    else if (c.getMaxRedemptions() != null && c.getRedemptions() >= c.getMaxRedemptions()) status = "USED_UP";
    else status = "ACTIVE";
    return new PromoCodeView(c.getCode(), c.getDescription(), c.getType(), c.getValue(),
        c.getMinOrderAmount(), c.getValidUntil(), c.getMaxRedemptions(), c.getRedemptions(),
        c.isActive(), status);
  }
}
