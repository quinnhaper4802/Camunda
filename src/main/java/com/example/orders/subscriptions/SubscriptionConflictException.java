package com.example.orders.subscriptions;

/** The action doesn't fit the subscription's status (e.g. resume while active). */
public class SubscriptionConflictException extends RuntimeException {
  public SubscriptionConflictException(String message) {
    super(message);
  }
}
