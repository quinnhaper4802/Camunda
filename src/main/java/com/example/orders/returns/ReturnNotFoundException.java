package com.example.orders.returns;

public class ReturnNotFoundException extends RuntimeException {
  public ReturnNotFoundException(String returnId) {
    super("Return " + returnId + " does not exist");
  }
}
