package com.example.orders.support;

/** The support case can't be opened or the step can't be started in its current state (HTTP 409). */
public class SupportConflictException extends RuntimeException {
  public SupportConflictException(String message) {
    super(message);
  }
}
