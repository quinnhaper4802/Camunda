package com.example.orders.process;

import com.example.orders.giftcards.GiftCardService;
import com.example.orders.inventory.InventoryService;
import com.example.orders.model.OrderItem;
import com.example.orders.model.OrderRequest;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.promotions.InvalidPromoCodeException;
import com.example.orders.promotions.PromotionService;
import com.example.orders.recall.RecalledProductException;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Service;

/** Places an order: what can be refused at once, the order record, and the process instance. */
@Service
public class OrderPlacement {

  private final OrderService orders;
  private final OrderProcessService process;
  private final InventoryService inventory;
  private final PromotionService promotions;
  private final GiftCardService giftCards;

  public OrderPlacement(OrderService orders, OrderProcessService process, InventoryService inventory,
      PromotionService promotions, GiftCardService giftCards) {
    this.orders = orders;
    this.process = process;
    this.inventory = inventory;
    this.promotions = promotions;
    this.giftCards = giftCards;
  }

  /** Throws what POST /orders answers with 400: a recalled product, or a code that can't be used. */
  public void check(OrderRequest request) {
    // Recalled products can't be ordered (the process would also refuse to reserve them)
    List<String> recalled = inventory.recalledAmong(request.items().stream().map(OrderItem::sku).toList());
    if (recalled != null && !recalled.isEmpty()) {
      throw new RecalledProductException(recalled);
    }
    // Tell the customer now if the code can't be used (the process checks it again when pricing)
    var code = promotions.check(request.promoCode(), BigDecimal.valueOf(request.amount()));
    if (code != null && !code.valid()) {
      throw new InvalidPromoCodeException(code.reason());
    }
    giftCards.check(request.giftCardCode()); // 400 on "giftCardCode" if unknown or empty
  }

  /** Call {@link #check} first. {@code source} says where the order came from, e.g. "api". */
  public OrderEntity place(String orderId, String source, OrderRequest request) {
    String tier = request.customerTier() == null ? "STANDARD" : request.customerTier();
    // Save first, so GET /orders/{id} works immediately; the process then fills in the rest
    orders.register(orderId, null, source, request.customerEmail(), tier, request.amount());
    long processInstanceKey = process.start(orderId, source, request);
    orders.register(orderId, processInstanceKey, source, request.customerEmail(), tier, request.amount());
    return orders.recordShippingRequest(orderId, OrderProcessService.shippingCountry(request),
        Boolean.TRUE.equals(request.expressShipping()));
  }
}
