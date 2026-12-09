package com.example.orders.ops;

/** The repair or migration doesn't fit the instance's current state (HTTP 409). */
public class OpsConflictException extends RuntimeException {
  public OpsConflictException(String message) {
    super(message);
  }
}
