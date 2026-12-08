package com.example.orders.recall;

import java.util.List;

/** An order asks for products that were recalled. */
public class RecalledProductException extends RuntimeException {
  public RecalledProductException(List<String> skus) {
    super((skus.size() == 1 ? "Product " : "Products ") + String.join(", ", skus)
        + (skus.size() == 1 ? " was" : " were") + " recalled and can't be ordered.");
  }
}
