package com.example.orders.recall;

/** The product was recalled already. */
public class RecallConflictException extends RuntimeException {
  public RecallConflictException(String message) {
    super(message);
  }
}
