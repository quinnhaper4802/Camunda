package com.example.orders.receipt;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ReservationView;
import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductRepository;
import com.example.orders.order.OrderConflictException;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnRepository;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportActionRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;

/**
 * The receipt of a paid order as a page to print or save as PDF: what was ordered, the discounts, how it
 * was paid and what was given back since. Orders have one amount and no price per item, so neither has this.
 */
@Service
public class Receipts {

  /** {@code quantity} of an item that went into the order. */
  public record Line(String sku, String name, int quantity) {}

  /** Money that went back: a cancelled order, an accepted return or a refund from a support case. */
  public record Refund(Instant at, String what, String reference, BigDecimal amount) {}

  public record Receipt(String orderId, Instant orderedAt, String customerEmail, String shippedTo, List<Line> lines,
      BigDecimal amount, BigDecimal discount, List<String> promotions, BigDecimal total, BigDecimal byGiftCard,
      String giftCard, BigDecimal byCard, String payment, List<Refund> refunds, BigDecimal kept) {}

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.ENGLISH);

  private final OrderService orders;
  private final InventoryService inventory;
  private final ProductRepository products;
  private final ReturnRepository returns;
  private final SupportActionRepository actions;

  public Receipts(OrderService orders, InventoryService inventory, ProductRepository products,
      ReturnRepository returns, SupportActionRepository actions) {
    this.orders = orders;
    this.inventory = inventory;
    this.products = products;
    this.returns = returns;
    this.actions = actions;
  }

  @Transactional(readOnly = true)
  public Receipt of(String orderId) {
    OrderEntity o = orders.get(orderId);
    BigDecimal byGiftCard = money(o.getGiftCardAmount());
    if (o.getTransactionId() == null && byGiftCard.signum() == 0) {
      throw new OrderConflictException("Order " + orderId + " has no receipt: it wasn't paid"
          + (o.getStatus().isFinal() ? "." : " yet."));
    }
    BigDecimal total = money(o.getAmountToPay());
    List<Refund> refunds = new ArrayList<>();
    if (o.getRefundId() != null || o.getStatus().isFinal() && !"COMPLETED".equals(o.getStatus().name())) {
      refunds.add(new Refund(o.getCompletedAt() == null ? o.getUpdatedAt() : o.getCompletedAt(), "Order cancelled",
          o.getRefundId(), total));
    }
    for (ReturnEntity r : returns.findByOrderIdOrderByCreatedAtDesc(orderId)) {
      if (r.getStatus() == ReturnStatus.REFUNDED && r.getRefundAmount() != null) {
        refunds.add(new Refund(r.getUpdatedAt(), "Return " + r.getReturnId(), r.getRefundId(), money(r.getRefundAmount())));
      }
    }
    for (SupportActionEntity a : actions.refundsOf(orderId)) {
      refunds.add(new Refund(a.getFinishedAt(), "Support case " + a.getCaseId(), null, money(a.getAmount())));
    }
    refunds.sort(java.util.Comparator.comparing(Refund::at, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
    BigDecimal back = refunds.stream().map(Refund::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    return new Receipt(orderId, o.getCreatedAt(), o.getCustomerEmail(),
        o.getShippedTo() != null ? o.getShippedTo() : o.getShippingAddress(),
        inventory.reservations(orderId).stream().map(this::line).toList(), money(o.getAmount()), money(o.getDiscount()),
        o.getPromotions() == null || o.getPromotions().isBlank() ? List.of() : List.of(o.getPromotions().split("\n")),
        total, byGiftCard, o.getGiftCardCode(), total.subtract(byGiftCard).max(BigDecimal.ZERO), o.getTransactionId(),
        refunds, total.subtract(back).max(BigDecimal.ZERO));
  }

  private Line line(ReservationView r) {
    return new Line(r.sku(), products.findById(r.sku()).map(ProductEntity::getName).orElse(r.sku()), r.quantity());
  }

  private static BigDecimal money(BigDecimal value) {
    return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
  }

  /** Every text goes through {@link #text}: names and addresses come from customers. */
  public static String html(Receipt r, ZoneId zone) {
    DateTimeFormatter time = TIME.withZone(zone);
    StringBuilder b = new StringBuilder();
    b.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">")
        .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        .append("<title>Receipt ").append(text(r.orderId())).append("</title>")
        .append("<link rel=\"stylesheet\" href=\"/receipt.css\"><script src=\"/receipt.js\" defer></script></head><body><main>")
        .append("<header><div><h1>Receipt</h1><p>").append(text(r.orderId())).append("<br>")
        .append(text(time.format(r.orderedAt()))).append("</p></div><p class=\"shop\"><strong>Order desk</strong><br>Camunda 8 order demo</p></header>")
        .append("<section class=\"to\"><h2>Customer</h2><p>").append(text(r.customerEmail()));
    if (r.shippedTo() != null && !r.shippedTo().isBlank()) {
      b.append("<br>").append(text(r.shippedTo()).replace("\n", "<br>"));
    }
    b.append("</p></section><table><thead><tr><th>Item</th><th>SKU</th><th class=\"num\">Quantity</th></tr></thead><tbody>");
    for (Line l : r.lines()) {
      b.append("<tr><td>").append(text(l.name())).append("</td><td>").append(text(l.sku())).append("</td><td class=\"num\">")
          .append(l.quantity()).append("</td></tr>");
    }
    b.append("</tbody></table><table class=\"sums\"><tbody>");
    row(b, "Ordered", r.amount(), "");
    if (r.discount().signum() > 0) {
      row(b, "Discounts" + (r.promotions().isEmpty() ? "" : ": " + String.join(", ", r.promotions())), r.discount().negate(), "");
    }
    row(b, "Total", r.total(), "total");
    if (r.byGiftCard().signum() > 0) {
      row(b, "Paid by gift card " + r.giftCard(), r.byGiftCard(), "");
    }
    if (r.byCard().signum() > 0) {
      row(b, "Paid by card, " + r.payment(), r.byCard(), "");
    }
    for (Refund f : r.refunds()) {
      row(b, "Refunded: " + f.what() + (f.reference() == null ? "" : " (" + f.reference() + ")")
          + (f.at() == null ? "" : ", " + time.format(f.at())), f.amount().negate(), "");
    }
    if (!r.refunds().isEmpty()) {
      row(b, "Paid after refunds", r.kept(), "total");
    }
    return b.append("</tbody></table><footer><p>Amounts in EUR. Demo data: this is not a tax invoice.</p>")
        .append("<button type=\"button\" id=\"print\">Print or save as PDF</button></footer></main></body></html>").toString();
  }

  private static void row(StringBuilder b, String label, BigDecimal amount, String css) {
    b.append("<tr class=\"").append(css).append("\"><td>").append(text(label)).append("</td><td class=\"num\">")
        .append(amount.signum() < 0 ? "−" : "").append(amount.abs().toPlainString()).append("</td></tr>");
  }

  private static String text(String value) {
    return HtmlUtils.htmlEscape(value == null ? "" : value, "UTF-8");
  }
}
