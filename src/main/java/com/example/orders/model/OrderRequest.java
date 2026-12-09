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
 *
 * <p>promoCode (optional): checked when the order is placed (400 if it can't be used) and applied
 * by the "Price order" step together with the automatic promotions.
 *
 * <p>shippingAddress (optional): where the parcel goes. POST /orders/{id}/address changes it
 * until the parcel is handed to the carrier.
 *
 * <p>giftCardCode (optional): checked when the order is placed (400 if unknown or empty); after
 * approval, "Pay with gift card" takes what it can and the card pays the rest.
 *
 * <p>shippingCountry (optional, two letters, default DE) and expressShipping (optional): the
 * "Choose carrier" decision in shipping-process picks carrier, service and cost from them and the
 * number of units.
 */
public record OrderRequest(
    @NotBlank @Email @Size(max = 200) String customerEmail,
    @Pattern(regexp = "STANDARD|VIP", message = "must be STANDARD or VIP") String customerTier,
    @Positive @DecimalMax("1000000") double amount,
    @NotEmpty @Size(max = 50) List<@Valid OrderItem> items,
    @Size(max = 40) String paymentMethod,
    boolean simulateShippingOutage,
    @Pattern(regexp = "[A-Za-z0-9-]{1,32}", message = "letters, digits and dashes only (max 32)") String promoCode,
    @Pattern(regexp = "[A-Za-z0-9-]{1,32}", message = "letters, digits and dashes only (max 32)") String giftCardCode,
    @Size(max = 300) String shippingAddress,
    @Pattern(regexp = "[A-Za-z]{2}", message = "two-letter country code, e.g. DE") String shippingCountry,
    Boolean expressShipping) {

  /** Without a shipping address. */
  public OrderRequest(String customerEmail, String customerTier, double amount, List<OrderItem> items,
      String paymentMethod, boolean simulateShippingOutage, String promoCode, String giftCardCode) {
    this(customerEmail, customerTier, amount, items, paymentMethod, simulateShippingOutage, promoCode, giftCardCode, null,
        null, null);
  }

  /** Without a promo code or gift card (keeps older callers and tests short). */
  public OrderRequest(String customerEmail, String customerTier, double amount, List<OrderItem> items,
      String paymentMethod, boolean simulateShippingOutage) {
    this(customerEmail, customerTier, amount, items, paymentMethod, simulateShippingOutage, null, null, null, null, null);
  }

  /** Without a gift card. */
  public OrderRequest(String customerEmail, String customerTier, double amount, List<OrderItem> items,
      String paymentMethod, boolean simulateShippingOutage, String promoCode) {
    this(customerEmail, customerTier, amount, items, paymentMethod, simulateShippingOutage, promoCode, null, null, null,
        null);
  }
}
