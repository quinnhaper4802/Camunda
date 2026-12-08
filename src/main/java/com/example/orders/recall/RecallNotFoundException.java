package com.example.orders.recall;

public class RecallNotFoundException extends RuntimeException {
  public RecallNotFoundException(String recallId) {
    super("Recall " + recallId + " not found");
  }
}
