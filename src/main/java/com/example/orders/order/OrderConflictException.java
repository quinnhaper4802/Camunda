package com.example.orders.order;

/** The request doesn't fit the order's current status (e.g. cancelling a completed order). */
public class OrderConflictException extends RuntimeException {

  public OrderConflictException(String message) {
    super(message);
  }
}
