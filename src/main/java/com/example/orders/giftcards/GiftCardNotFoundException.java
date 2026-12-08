package com.example.orders.giftcards;

/** No gift card with this code (HTTP 404). */
public class GiftCardNotFoundException extends RuntimeException {
  public GiftCardNotFoundException(String code) {
    super("Gift card " + code + " not found.");
  }
}
