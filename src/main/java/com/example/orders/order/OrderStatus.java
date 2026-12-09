package com.example.orders.order;

/** Business status of an order, as stored in the order database. */
public enum OrderStatus {
  RECEIVED(false),
  PAID(false),
  SHIPPED(false),
  DELAYED(false),
  COMPLETED(true),
  CANCELLED_NO_STOCK(true),
  REJECTED(true),
  PAYMENT_FAILED(true),
  CANCELLED(true);

  private final boolean finalStatus;

  OrderStatus(boolean finalStatus) {
    this.finalStatus = finalStatus;
  }

  /** True when the order process has ended and the order can no longer change. */
  public boolean isFinal() {
    return finalStatus;
  }

  /** Maps the template of a "Notify customer" task to the status it ends in (null = no change). */
  public static OrderStatus fromNotificationTemplate(String template) {
    return switch (template) {
      case "OUT_OF_STOCK" -> CANCELLED_NO_STOCK;
      case "ORDER_REJECTED", "ORDER_BLOCKED" -> REJECTED;
      case "PAYMENT_FAILED" -> PAYMENT_FAILED;
      case "DELIVERY_DELAYED" -> DELAYED;
      case "ORDER_COMPLETED" -> COMPLETED;
      case "ORDER_CANCELLED", "ORDER_RECALLED" -> CANCELLED;
      default -> null;
    };
  }
}
