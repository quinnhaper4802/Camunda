package com.example.orders.promotions;

/** The customer entered a promo code that can't be used for this order (HTTP 400 on "promoCode"). */
public class InvalidPromoCodeException extends RuntimeException {
  public InvalidPromoCodeException(String message) {
    super(message);
  }
}
