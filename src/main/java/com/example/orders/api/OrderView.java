package com.example.orders.api;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * JSON shape of an order in API responses. {@code amount} is what was ordered; {@code total} is
 * what the customer pays after promotions (null until the order is priced).
 */
public record OrderView(
    String orderId,
    OrderStatus status,
    String source,
    String customerEmail,
    String customerTier,
    BigDecimal amount,
    BigDecimal amountUsd,
    BigDecimal discount,
    BigDecimal total,
    String promoCode,
    String promoCodeStatus,
    List<String> promotions,
    String giftCardCode,
    BigDecimal giftCardAmount,
    List<String> backorderSkus,
    Instant backorderUntil,
    List<com.example.orders.order.FraudCheck> fraudChecks,
    Instant approvalDueAt,
    String approvalGroup,
    int approvalReminders,
    int approvalsNeeded,
    java.util.Map<Integer, String> approvalDecidedBy,
    Instant approvalEscalatedAt,
    String transactionId,
    String refundId,
    String trackingNumber,
    String shippingAddress,
    String shippedTo,
    int addressChanges,
    String addressChangeNote,
    String lastNotification,
    String recalledSku,
    Long processInstanceKey,
    Instant createdAt,
    Instant updatedAt,
    Instant completedAt,
    Shipping shipping) {

  /** Where to, how fast, and what the "Choose carrier" decision picked (null until "Ship order" ran). */
  public record Shipping(String country, boolean express, String carrier, String service, BigDecimal cost,
      Integer days) {}

  static OrderView of(OrderEntity order) {
    return new OrderView(order.getOrderId(), order.getStatus(), order.getSource(),
        order.getCustomerEmail(), order.getCustomerTier(), order.getAmount(), order.getAmountUsd(),
        order.getDiscount(), order.getTotal(), order.getPromoCode(), order.getPromoCodeStatus(),
        order.getPromotions() == null || order.getPromotions().isBlank() ? List.of()
            : List.of(order.getPromotions().split("\n")),
        order.getGiftCardCode(), order.getGiftCardAmount(),
        order.getBackorderSkus(), order.getBackorderUntil(),
        order.getFraudChecks(),
        order.getApprovalDueAt(), order.getApprovalGroup(), order.getApprovalReminders(),
        order.getApprovalsNeeded(), order.getApprovalDecidedBy(),
        order.getApprovalEscalatedAt(),
        order.getTransactionId(), order.getRefundId(), order.getTrackingNumber(),
        order.getShippingAddress(), order.getShippedTo(), order.getAddressChanges(), order.getAddressChangeNote(),
        order.getLastNotification(), order.getRecalledSku(), order.getProcessInstanceKey(), order.getCreatedAt(),
        order.getUpdatedAt(), order.getCompletedAt(),
        new Shipping(order.getShippingCountry() == null ? "DE" : order.getShippingCountry(), order.isExpressShipping(),
            order.getCarrier(), order.getCarrierService(), order.getShippingCost(), order.getDeliveryDays()));
  }
}
