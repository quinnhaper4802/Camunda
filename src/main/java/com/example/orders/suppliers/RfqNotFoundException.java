package com.example.orders.suppliers;

/** No request for quotes with this id, or this supplier wasn't asked (HTTP 404). */
public class RfqNotFoundException extends RuntimeException {
  public RfqNotFoundException(String message) {
    super(message);
  }
}
