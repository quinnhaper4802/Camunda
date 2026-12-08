package com.example.orders.inventory;

/** A recalled product's stock and reorder settings are frozen: its units are in quarantine. */
public class ProductRecalledException extends RuntimeException {
  public ProductRecalledException(String sku) {
    super("Product " + sku + " was recalled: its stock is in quarantine and its stock and reorder "
        + "settings can't be changed (the name can).");
  }
}
