package com.example.orders.api;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;

/** JSON shape of an order in API responses. */
public record OrderView(
    String orderId,
    OrderStatus status,
    String source,
    String customerEmail,
    String customerTier,
    BigDecimal amount,
    BigDecimal amountUsd,
    String transactionId,
    String refundId,
    String trackingNumber,
    String lastNotification,
    Long processInstanceKey,
    Instant createdAt,
    Instant updatedAt,
    Instant completedAt) {

  static OrderView of(OrderEntity order) {
    return new OrderView(order.getOrderId(), order.getStatus(), order.getSource(),
        order.getCustomerEmail(), order.getCustomerTier(), order.getAmount(), order.getAmountUsd(),
        order.getTransactionId(), order.getRefundId(), order.getTrackingNumber(),
        order.getLastNotification(), order.getProcessInstanceKey(), order.getCreatedAt(),
        order.getUpdatedAt(), order.getCompletedAt());
  }
}
