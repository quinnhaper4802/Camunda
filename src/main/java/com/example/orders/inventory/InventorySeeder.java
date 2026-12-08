package com.example.orders.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Fills an empty product table with demo products on startup. Existing data is never touched.
 * SKUs starting with "OOS-" are discontinued and have no stock, for the out-of-stock scenario.
 */
@Component
public class InventorySeeder implements ApplicationRunner {

  private static final Logger LOG = LoggerFactory.getLogger(InventorySeeder.class);

  private final ProductRepository products;

  public InventorySeeder(ProductRepository products) {
    this.products = products;
  }

  @Override
  @Transactional
  public void run(ApplicationArguments args) {
    if (products.count() > 0) {
      return;
    }
    //                          sku       name                              stock reorderAt reorderQty
    products.save(new ProductEntity("SKU-1", "Wireless mouse", 120, 20, 100));
    products.save(new ProductEntity("SKU-2", "USB-C cable (2 m)", 250, 40, 200));
    products.save(new ProductEntity("SKU-3", "Laptop stand", 60, 10, 40));
    products.save(new ProductEntity("SKU-4", "Mechanical keyboard", 45, 10, 30));
    products.save(new ProductEntity("SKU-5", "HD webcam", 30, 8, 25));
    products.save(new ProductEntity("SKU-6", "Noise-cancelling headset", 25, 5, 20));
    products.save(new ProductEntity("SKU-7", "27\" 4K monitor", 15, 5, 10));
    products.save(new ProductEntity("SKU-8", "Docking station", 8, 5, 10));
    products.save(new ProductEntity("OOS-1", "Limited edition keyboard", 0, 0, 0));
    products.save(new ProductEntity("OOS-9", "Vintage trackball", 0, 0, 0));
    products.save(new ProductEntity("OOS-42", "Collector's mouse pad", 0, 0, 0));
    LOG.info("Created {} demo products", products.count());
  }
}
