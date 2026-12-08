package com.example.orders.giftcards;

/** The customer entered a gift card that can't pay for anything (HTTP 400 on "giftCardCode"). */
public class InvalidGiftCardException extends RuntimeException {
  public InvalidGiftCardException(String message) {
    super(message);
  }
}
