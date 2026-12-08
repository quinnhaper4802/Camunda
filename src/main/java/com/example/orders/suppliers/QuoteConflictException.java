package com.example.orders.suppliers;

/** The supplier already answered this request for quotes (HTTP 409). */
public class QuoteConflictException extends RuntimeException {
  public QuoteConflictException(String message) {
    super(message);
  }
}
