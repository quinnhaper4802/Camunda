package com.example.orders.suppliers;

import com.example.orders.config.AppProperties;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Plays the three suppliers: after each one's answering time (a few seconds) it answers the
 * request for quotes through the {@link SupplierPortal}, like a real supplier calling our API.
 * ACME and Bolt answer within 4 seconds; Cargo takes 6 to 12, so with "2 quotes are enough" it is
 * usually too late. Turn it off (app.quotes.simulate-suppliers=false) to answer yourself.
 */
@Component
public class SupplierSimulator {

  private static final Logger LOG = LoggerFactory.getLogger(SupplierSimulator.class);

  private final SupplierPortal portal;
  private final AppProperties properties;
  private final AtomicBoolean enabled;
  private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
    Thread t = new Thread(r, "supplier-simulator");
    t.setDaemon(true);
    return t;
  });

  public SupplierSimulator(SupplierPortal portal, AppProperties properties) {
    this.portal = portal;
    this.properties = properties;
    this.enabled = new AtomicBoolean(properties.quotes().simulateSuppliers());
  }

  public boolean isEnabled() {
    return enabled.get();
  }

  /** Switch the simulated suppliers on or off (tests, demos). */
  public void setEnabled(boolean on) {
    enabled.set(on);
  }

  /** Schedules the supplier's answer, if the simulation is on. */
  public void answerLater(String rfqId, String supplierId, String sku) {
    Supplier supplier = Supplier.byId(supplierId).orElse(null);
    if (supplier == null || !enabled.get()) {
      return;
    }
    long delay = ThreadLocalRandom.current().nextLong(supplier.minAnswerMillis(), supplier.maxAnswerMillis() + 1);
    scheduler.schedule(() -> {
      try {
        portal.answer(rfqId, supplier.id(), supplier.unitPrice(sku),
            supplier.leadTime(properties.inventory().supplierLeadTime()));
      } catch (RuntimeException e) {
        LOG.warn("[supplier-simulator] {} could not answer {}: {}", supplier.id(), rfqId, e.getMessage());
      }
    }, delay, TimeUnit.MILLISECONDS);
  }

  @PreDestroy
  void stop() {
    scheduler.shutdownNow();
  }
}
