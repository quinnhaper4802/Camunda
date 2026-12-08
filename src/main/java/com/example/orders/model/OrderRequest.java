package com.example.orders.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Body of POST /orders.
 *
 * <p>Simulation switches:
 * <ul>
 *   <li>customerTier "VIP": never needs approval (see the DMN table)</li>
 *   <li>amount over 1000 (non-VIP): AI risk review, then a manager approves in Tasklist</li>
 *   <li>a SKU starting with "OOS-": that item is out of stock</li>
 *   <li>paymentMethod "DECLINED-CARD": the payment worker throws the CARD_DECLINED BPMN error</li>
 *   <li>simulateShippingOutage true: the shipping worker fails until retries run out (incident)</li>
 * </ul>
 */
public record OrderRequest(
    @NotBlank @Email @Size(max = 200) String customerEmail,
    @Pattern(regexp = "STANDARD|VIP", message = "must be STANDARD or VIP") String customerTier,
    @Positive @DecimalMax("1000000") double amount,
    @NotEmpty @Size(max = 50) List<@Valid OrderItem> items,
    @Size(max = 40) String paymentMethod,
    boolean simulateShippingOutage) {}
