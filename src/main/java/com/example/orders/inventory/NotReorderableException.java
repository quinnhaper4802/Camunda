package com.example.orders.inventory;

/** The product is discontinued (reorder quantity 0) or recalled, so it can't be restocked. */
public class NotReorderableException extends RuntimeException {
  public NotReorderableException(String sku) {
    super("Product " + sku + " is discontinued (reorder quantity 0) and can't be restocked");
  }

  public NotReorderableException(String sku, String why) {
    super("Product " + sku + " " + why + " and can't be restocked");
  }

  static NotReorderableException recalled(String sku) {
    return new NotReorderableException(sku, "was recalled");
  }
}
