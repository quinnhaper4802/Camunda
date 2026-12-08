package com.example.orders.promotions;

public class PromoCodeNotFoundException extends RuntimeException {
  public PromoCodeNotFoundException(String code) {
    super("Promo code " + code + " does not exist");
  }
}
