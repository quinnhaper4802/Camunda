package com.example.orders.returns;

import java.math.BigDecimal;
import java.time.Instant;

/** JSON shape of a return in API responses. */
public record ReturnView(
    String returnId,
    String orderId,
    ReturnStatus status,
    String reason,
    String customerComment,
    String returnLabel,
    String condition,
    String inspectionNote,
    String refundId,
    BigDecimal refundAmount,
    BigDecimal giftCardRefund,
    boolean restocked,
    String lastNotification,
    Long processInstanceKey,
    Instant createdAt,
    Instant updatedAt) {

  public static ReturnView of(ReturnEntity r) {
    return new ReturnView(r.getReturnId(), r.getOrderId(), r.getStatus(), r.getReason(),
        r.getCustomerComment(), r.getReturnLabel(), r.getCondition(), r.getInspectionNote(),
        r.getRefundId(), r.getRefundAmount(), r.getGiftCardRefund(), r.isRestocked(), r.getLastNotification(),
        r.getProcessInstanceKey(), r.getCreatedAt(), r.getUpdatedAt());
  }
}
