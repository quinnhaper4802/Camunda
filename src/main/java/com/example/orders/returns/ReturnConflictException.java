package com.example.orders.returns;

/** The return can't be requested or changed in its current state (HTTP 409). */
public class ReturnConflictException extends RuntimeException {
  public ReturnConflictException(String message) {
    super(message);
  }
}
