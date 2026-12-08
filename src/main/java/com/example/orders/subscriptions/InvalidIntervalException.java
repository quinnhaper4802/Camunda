package com.example.orders.subscriptions;

/** The delivery interval isn't a usable ISO-8601 duration. */
public class InvalidIntervalException extends RuntimeException {
  public InvalidIntervalException(String message) {
    super(message);
  }
}
