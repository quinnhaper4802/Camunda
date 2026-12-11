package com.example.orders.order;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.inventory.InventoryService.ReservationView;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.model.OrderItem;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * "Order again": fills a new order from an old one. It only suggests; nothing is ordered until
 * somebody sends the result to POST /orders, which checks and prices it like any other order.
 */
@Service
public class OrderAgain {

  /**
   * @param items without recalled and unknown products, which can't be ordered
   * @param notes what is different from the old order, and what may go wrong
   */
  public record Draft(String copyOf, String customerEmail, String customerTier, BigDecimal amount, List<OrderItem> items,
      String shippingAddress, String shippingCountry, boolean expressShipping, List<String> notes) {}

  private final OrderService orders;
  private final InventoryService inventory;

  public OrderAgain(OrderService orders, InventoryService inventory) {
    this.orders = orders;
    this.inventory = inventory;
  }

  // Not one transaction: an unknown product is an exception inside InventoryService, which would spoil it
  public Draft of(String orderId) {
    OrderEntity o = orders.get(orderId);
    List<ReservationView> lines = inventory.reservations(orderId);
    if (lines.isEmpty()) {
      throw new OrderConflictException("Order " + orderId + " has no items to copy: its stock was never asked for.");
    }
    List<String> notes = new ArrayList<>();
    List<OrderItem> items = new ArrayList<>();
    Map<String, Integer> units = new LinkedHashMap<>();
    Map<String, ProductView> products = new LinkedHashMap<>();
    for (ReservationView line : lines) {
      ProductView product = products.computeIfAbsent(line.sku(), this::productOrNull);
      if (product == null || "RECALLED".equals(product.status())) {
        String note = line.sku() + (product == null ? " is not a product any more" : " was recalled") + ", so it is left out.";
        if (!notes.contains(note)) {
          notes.add(note);
        }
        continue;
      }
      items.add(new OrderItem(line.sku(), line.quantity()));
      units.merge(line.sku(), line.quantity(), Integer::sum);
    }
    if (items.size() < lines.size()) {
      notes.add("Check the amount: it is the old order's, with every item.");
    }
    units.forEach((sku, quantity) -> {
      ProductView product = products.get(sku);
      if (product.stock() < quantity) {
        notes.add("%s: %d wanted, %s in stock%s.".formatted(sku, quantity, product.stock() == 0 ? "none" : product.stock(),
            product.reorderQuantity() > 0 ? "; the order would wait for a restock" : " and no more will come"));
      }
    });
    if (o.getPromoCode() != null) {
      notes.add("Promo code " + o.getPromoCode() + " is not copied: each order has to enter it again.");
    }
    if (o.getGiftCardCode() != null) {
      notes.add("Gift card " + o.getGiftCardCode() + " is not copied.");
    }
    return new Draft(orderId, o.getCustomerEmail(), o.getCustomerTier(), o.getAmount(), items, o.getShippingAddress(),
        o.getShippingCountry(), o.isExpressShipping(), notes);
  }

  private ProductView productOrNull(String sku) {
    try {
      return inventory.product(sku);
    } catch (ProductNotFoundException e) {
      return null;
    }
  }
}
