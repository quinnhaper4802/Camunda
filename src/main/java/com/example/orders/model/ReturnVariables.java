package com.example.orders.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Typed view of return-process variables, used with @VariablesAsType. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReturnVariables(
    String returnId,
    String orderId,
    String customerEmail,
    Double amount,
    String reason,
    String returnLabel,
    Boolean accepted,
    String condition,
    String inspectionNote,
    String refundId,
    Double refundAmount,
    Double giftCardRefund) {}
