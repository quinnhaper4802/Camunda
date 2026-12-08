package com.example.orders.api;

import com.example.orders.model.OrderItem;
import com.example.orders.process.PromotionDecision;
import com.example.orders.promotions.PromotionService;
import com.example.orders.promotions.PromotionService.Pricing;
import com.example.orders.promotions.PromotionService.PromoCodeView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API for promotions.
 *
 * <ul>
 *   <li>POST /promotions/quote: price preview for an order that isn't placed yet</li>
 *   <li>GET /promo-codes, GET /promo-codes/{code}: promo codes with uses and status</li>
 *   <li>PUT /promo-codes/{code}: create or change a code</li>
 * </ul>
 */
@Validated
@RestController
public class PromotionController {

  /** Body of POST /promotions/quote: the same fields as an order. */
  public record QuoteRequest(
      @Pattern(regexp = "STANDARD|VIP", message = "must be STANDARD or VIP") String customerTier,
      @Positive @DecimalMax("1000000") double amount,
      @NotEmpty @Size(max = 50) List<@Valid OrderItem> items,
      @Pattern(regexp = "[A-Za-z0-9-]{1,32}", message = "letters, digits and dashes only (max 32)") String promoCode) {}

  /** Body of PUT /promo-codes/{code}. */
  public record PromoCodeRequest(
      @NotBlank @Size(max = 120) String description,
      @NotNull @Pattern(regexp = "PERCENT|FIXED", message = "must be PERCENT or FIXED") String type,
      @NotNull @Positive @DecimalMax("1000000") BigDecimal value,
      @PositiveOrZero @DecimalMax("1000000") BigDecimal minOrderAmount,
      Instant validUntil,
      @Positive Integer maxRedemptions,
      @NotNull Boolean active) {

    @AssertTrue(message = "a percentage can be at most 100")
    public boolean isPercentInRange() {
      return !"PERCENT".equals(type) || value == null || value.compareTo(BigDecimal.valueOf(100)) <= 0;
    }
  }

  private final PromotionService promotions;
  private final PromotionDecision decision;

  public PromotionController(PromotionService promotions, PromotionDecision decision) {
    this.promotions = promotions;
    this.decision = decision;
  }

  /** Evaluates the order-promotions DMN table in Camunda, then adds the promo code. */
  @PostMapping("/promotions/quote")
  public Pricing quote(@Valid @RequestBody QuoteRequest request) {
    var automatic = decision.automaticPromotions(request.customerTier(), request.amount(), request.items());
    return promotions.quote(BigDecimal.valueOf(request.amount()), automatic, request.promoCode());
  }

  @GetMapping("/promo-codes")
  public List<PromoCodeView> codes() {
    return promotions.codes();
  }

  @GetMapping("/promo-codes/{code}")
  public PromoCodeView code(@PathVariable String code) {
    return promotions.code(code);
  }

  @PutMapping("/promo-codes/{code}")
  public PromoCodeView save(
      @PathVariable @Pattern(regexp = "[A-Za-z0-9-]{1,32}", message = "letters, digits and dashes only (max 32)") String code,
      @Valid @RequestBody PromoCodeRequest request) {
    return promotions.save(code, request.description().trim(), request.type(), request.value(),
        request.minOrderAmount(), request.validUntil(), request.maxRedemptions(), request.active());
  }
}
