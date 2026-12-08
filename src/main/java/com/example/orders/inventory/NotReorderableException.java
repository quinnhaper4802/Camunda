package com.example.orders.inventory;

/** The product is discontinued (reorder quantity 0), so it can't be restocked. */
public class NotReorderableException extends RuntimeException {
  public NotReorderableException(String sku) {
    super("Product " + sku + " is discontinued (reorder quantity 0) and can't be restocked");
  }
}
