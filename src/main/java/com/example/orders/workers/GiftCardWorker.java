package com.example.orders.workers;

import com.example.orders.giftcards.GiftCardService;
import com.example.orders.order.OrderService;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * "Pay with gift card" (redeem-gift-card) and its compensation handler "Give gift card balance
 * back" (restore-gift-card).
 *
 * <p>Paying is two steps that must both succeed: the gift card first, then the card for the rest.
 * If the card is declined (or the order is cancelled or recalled later), the compensation throw
 * events run "Give gift card balance back" for the completed gift card step, the same way they
 * run "Refund payment" for a completed card charge. That's a saga: each step has its own undo.
 */
@Component
public class GiftCardWorker {

  private final GiftCardService giftCards;
  private final OrderService orders;

  public GiftCardWorker(GiftCardService giftCards, OrderService orders) {
    this.giftCards = giftCards;
    this.orders = orders;
  }

  @JobWorker(type = "redeem-gift-card")
  public Map<String, Object> redeem(
      @Variable("orderId") String orderId,
      @Variable(name = "giftCardCode", optional = true) String giftCardCode,
      @Variable(name = "total", optional = true) Double total,
      @Variable("amount") Double amount) {

    BigDecimal toPay = BigDecimal.valueOf(total != null ? total : amount).setScale(2, RoundingMode.HALF_UP);
    BigDecimal taken = giftCards.redeem(orderId, giftCardCode, toPay);
    BigDecimal rest = toPay.subtract(taken);
    orders.recordGiftCard(orderId, GiftCardService.normalize(giftCardCode), taken, rest.signum() <= 0);

    // The "Rest to pay by card?" gateway reads cardAmount; charge-card charges it
    return Map.of("giftCardAmount", taken, "cardAmount", rest);
  }

  @JobWorker(type = "restore-gift-card")
  public Map<String, Object> restore(@Variable("orderId") String orderId) {
    return Map.of("giftCardRestored", giftCards.restore(orderId));
  }
}
