package com.example.orders.subscriptions;

public class SubscriptionNotFoundException extends RuntimeException {
  public SubscriptionNotFoundException(String id) {
    super("Subscription " + id + " not found");
  }
}
