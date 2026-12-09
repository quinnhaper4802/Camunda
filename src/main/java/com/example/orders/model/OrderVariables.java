package com.example.orders.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * Typed view of the process variables, used with @VariablesAsType.
 * Unknown variables are ignored, so the process can add more without breaking workers.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderVariables(
    String orderId,
    String orderSource,
    String customerEmail,
    String customerTier,
    Double amount,
    Double amountUsd,
    List<OrderItem> items,
    String paymentMethod,
    Boolean simulateShippingOutage,
    Map<String, Object> stockCheck,
    Boolean approved,
    String approvalComment,
    String transactionId,
    String trackingNumber,
    String shippingAddress) {}
