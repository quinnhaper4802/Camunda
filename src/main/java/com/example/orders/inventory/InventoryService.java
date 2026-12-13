package com.example.orders.inventory;

import com.example.orders.inventory.StockMovementEntity.Kind;
import com.example.orders.inventory.StockReservationEntity.Status;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stock levels and reservations. Every method is idempotent, because Camunda delivers each job
 * at least once: a retried job gets the same answer and never moves stock twice.
 */
@Service
public class InventoryService {

  private static final Logger LOG = LoggerFactory.getLogger(InventoryService.class);

  private final ProductRepository products;
  private final StockReservationRepository reservations;
  private final StockMovementRepository movements;

  public InventoryService(ProductRepository products, StockReservationRepository reservations, StockMovementRepository movements) {
    this.products = products;
    this.reservations = reservations;
    this.movements = movements;
  }

  /** Result of reserving one order line. {@code restockNeeded}: start a restock for the SKU now. */
  /**
   * @param backorderable for a line that could not be reserved: true if the order can wait for a
   *     restock (the product exists, is not recalled and is still reordered)
   */
  public record ReservationResult(String sku, int quantity, boolean reserved, String reason,
      boolean restockNeeded, boolean backorderable) {}

  /** A product as shown in the API and dashboard. */
  public record ProductView(String sku, String name, int stock, int reserved, int reorderLevel,
      int reorderQuantity, boolean restockRequested, String status, int quarantined) {}

  /** One change of the stock. {@code quarantined}: units that went to quarantine instead of the shelf. */
  public record Movement(long id, Instant at, String kind, int change, int stockBefore, int stockAfter, int quarantined,
      String reference) {}

  /** {@code total}: how many movements there are; {@code stock}: what is on the shelf now. */
  public record Movements(String sku, String name, int stock, long total, List<Movement> movements) {}

  /** One order line's reservation as shown in the API and dashboard. */
  public record ReservationView(int lineNo, String sku, int quantity, Status status, String reason) {}

  /** What the restock process should order. */
  public record PurchaseOrder(String sku, String name, int quantity) {}

  /** Takes stock for one order line if there is enough. */
  @Transactional
  public ReservationResult reserve(String orderId, int lineNo, String sku, int quantity) {
    var existing = reservations.findByOrderIdAndLineNo(orderId, lineNo);
    if (existing.isPresent()) { // retried job: same answer, no second stock movement
      StockReservationEntity r = existing.get();
      boolean reserved = r.getStatus() != Status.UNAVAILABLE;
      return new ReservationResult(r.getSku(), r.getQuantity(), reserved, r.getReason(), false,
          !reserved && backorderable(products.findById(r.getSku()).orElse(null)));
    }

    ProductEntity product = products.findForUpdate(sku).orElse(null);
    if (product == null || product.isRecalled() || product.getStock() < quantity) {
      String reason = product == null ? "Unknown product"
          : product.isRecalled() ? "Recalled"
          : product.getStock() == 0 ? "Out of stock" : "Only " + product.getStock() + " in stock";
      reservations.save(new StockReservationEntity(orderId, lineNo, sku, quantity, Status.UNAVAILABLE, reason));
      return new ReservationResult(sku, quantity, false, reason, false, backorderable(product));
    }

    product.setStock(product.getStock() - quantity);
    moved(product, Kind.RESERVED, product.getStock() + quantity, 0, orderId);
    reservations.save(new StockReservationEntity(orderId, lineNo, sku, quantity, Status.RESERVED, null));

    boolean restockNeeded = !product.isDiscontinued()
        && product.getStock() <= product.getReorderLevel()
        && !product.isRestockRequested();
    if (restockNeeded) {
      product.setRestockRequested(true); // only the first order that hits the level triggers it
    }
    return new ReservationResult(sku, quantity, true, null, restockNeeded, false);
  }

  /** An order can wait for this product: it exists, is not recalled and the supplier still delivers it. */
  private static boolean backorderable(ProductEntity product) {
    return product != null && !product.isRecalled() && !product.isDiscontinued();
  }

  /**
   * A back-ordered order tries again: forgets its lines that could not be reserved, so the next
   * "Reserve stock" asks the warehouse again for them (reserved lines stay held). Returns how many.
   */
  @Transactional
  public int forgetUnavailable(String orderId) {
    List<StockReservationEntity> lines = reservations.findByOrderIdAndStatus(orderId, Status.UNAVAILABLE);
    reservations.deleteAll(lines);
    return lines.size();
  }

  /**
   * Puts all still-reserved stock of an order back on the shelf (units of a recalled product go to
   * quarantine instead). Returns how many lines were released.
   */
  @Transactional
  public int release(String orderId) {
    List<StockReservationEntity> held = reservations.findByOrderIdAndStatus(orderId, Status.RESERVED);
    for (StockReservationEntity r : held) {
      products.findForUpdate(r.getSku()).ifPresent(p -> putBack(p, r.getQuantity(), Kind.RELEASED, orderId));
      r.setStatus(Status.RELEASED);
    }
    return held.size();
  }

  /** Units coming back to the warehouse: sellable stock, or quarantine if the product was recalled. */
  private void putBack(ProductEntity product, int units, Kind kind, String reference) {
    int before = product.getStock();
    if (product.isRecalled()) {
      product.addQuarantined(units);
    } else {
      product.setStock(before + units);
    }
    moved(product, kind, before, product.isRecalled() ? units : 0, reference);
  }

  /** Writes a change down in the transaction that makes it, so the history can't differ from the stock. */
  private void moved(ProductEntity product, Kind kind, int before, int quarantined, String reference) {
    movements.save(new StockMovementEntity(product.getSku(), kind, before, product.getStock(), quarantined, reference));
  }

  /** The latest changes of a product's stock, the last one first. */
  @Transactional(readOnly = true)
  public Movements movements(String sku, int limit) {
    ProductEntity product = products.findById(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    return new Movements(sku, product.getName(), product.getStock(), movements.countBySku(sku),
        movements.findBySkuOrderByIdDesc(sku, PageRequest.of(0, limit)).stream().map(m -> new Movement(m.getId(), m.getAt(), m.getKind(),
            m.getStockAfter() - m.getStockBefore(), m.getStockBefore(), m.getStockAfter(), m.getQuarantined(), m.getReference())).toList());
  }

  /** The order shipped: its reserved stock has left the warehouse for good. */
  @Transactional
  public int commit(String orderId) {
    List<StockReservationEntity> held = reservations.findByOrderIdAndStatus(orderId, Status.RESERVED);
    held.forEach(r -> r.setStatus(Status.COMMITTED));
    return held.size();
  }

  /**
   * A returned order passed inspection: its shipped (committed) items go back on the shelf.
   * Not idempotent on its own; the caller (ReturnService) guards it with the return's
   * "restocked" flag in the same transaction. Returns the quantity added per SKU; units of a
   * recalled product go to quarantine and are not in the result.
   */
  @Transactional
  public Map<String, Integer> returnToStock(String orderId) {
    Map<String, Integer> added = new java.util.LinkedHashMap<>();
    for (StockReservationEntity r : reservations.findByOrderIdAndStatus(orderId, Status.COMMITTED)) {
      products.findForUpdate(r.getSku()).ifPresent(p -> {
        putBack(p, r.getQuantity(), Kind.RETURNED, orderId);
        if (!p.isRecalled()) {
          added.merge(r.getSku(), r.getQuantity(), Integer::sum);
        }
      });
    }
    return added;
  }

  /**
   * Marks a product as recalled: from now on no order can reserve it and it is never restocked.
   *
   * @throws ProductNotFoundException if the SKU is unknown
   * @return false if it was already recalled
   */
  @Transactional
  public boolean markRecalled(String sku) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (product.isRecalled()) {
      return false;
    }
    product.setRecalled(true);
    LOG.info("[inventory] {} recalled", sku);
    return true;
  }

  /** Undoes {@link #markRecalled} when the recall couldn't be started. */
  @Transactional
  public void unmarkRecalled(String sku) {
    products.findForUpdate(sku).ifPresent(p -> p.setRecalled(false));
  }

  /** Moves all units on the shelf of a recalled product to quarantine. Returns how many moved. */
  @Transactional
  public int quarantineShelfStock(String sku) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    int units = product.getStock();
    product.addQuarantined(units);
    product.setStock(0);
    if (units > 0) {
      moved(product, Kind.QUARANTINED, units, units, null);
    }
    LOG.info("[inventory] {} quarantined {} units", sku, units);
    return units;
  }

  /** The SKUs from the given list that were recalled. */
  @Transactional(readOnly = true)
  public List<String> recalledAmong(java.util.Collection<String> skus) {
    return products.findAllById(new java.util.LinkedHashSet<>(skus)).stream()
        .filter(ProductEntity::isRecalled)
        .map(ProductEntity::getSku)
        .sorted()
        .toList();
  }

  /** Orders whose items with this SKU have left the warehouse (shipped or delivered). */
  @Transactional(readOnly = true)
  public List<String> ordersThatShipped(String sku) {
    return reservations.findOrderIdsBySkuAndStatus(sku, Status.COMMITTED);
  }

  /** Called by the restock process: what to order. Throws if the product can't be reordered. */
  @Transactional
  public PurchaseOrder purchaseOrderFor(String sku) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (product.isDiscontinued() || product.isRecalled()) {
      product.setRestockRequested(false);
      throw product.isRecalled() ? NotReorderableException.recalled(sku) : new NotReorderableException(sku);
    }
    product.setRestockRequested(true);
    return new PurchaseOrder(sku, product.getName(), product.getReorderQuantity());
  }

  /** The supplier delivered. Booking the same purchase order twice has no effect. */
  @Transactional
  public int addStock(String sku, int quantity, String purchaseOrderId) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (purchaseOrderId != null && purchaseOrderId.equals(product.getLastPurchaseOrderId())) {
      return product.getStock();
    }
    putBack(product, quantity, Kind.DELIVERED, purchaseOrderId); // a delivery that arrives after a recall goes straight to quarantine
    product.setLastPurchaseOrderId(purchaseOrderId);
    product.setRestockRequested(false);
    return product.getStock();
  }

  /** Marks a manual restock (dashboard / API). Throws if unknown or discontinued. */
  @Transactional
  public void requestRestock(String sku) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (product.isRecalled()) {
      throw NotReorderableException.recalled(sku);
    }
    if (product.isDiscontinued()) {
      throw new NotReorderableException(sku);
    }
    product.setRestockRequested(true);
  }

  /** Publishing the LowStock message failed: allow the next order to trigger the restock again. */
  @Transactional
  public void clearRestockRequest(String sku) {
    products.findById(sku).ifPresent(p -> p.setRestockRequested(false));
  }

  /**
   * Creates or updates a product (stock correction, new product, reorder settings).
   *
   * @throws ProductRecalledException if the product was recalled and stock or reorder settings change
   */
  @Transactional
  public ProductView save(String sku, String name, int stock, int reorderLevel, int reorderQuantity) {
    return save(sku, name, stock, reorderLevel, reorderQuantity, null);
  }

  /** {@code by}: who does this, for the stock history. */
  @Transactional
  public ProductView save(String sku, String name, int stock, int reorderLevel, int reorderQuantity, String by) {
    ProductEntity product = products.findForUpdate(sku).orElse(null);
    if (product == null) {
      product = products.save(new ProductEntity(sku, name, stock, reorderLevel, reorderQuantity));
      moved(product, Kind.CREATED, 0, 0, by);
    } else if (product.isRecalled()) {
      if (stock != product.getStock() || reorderLevel != product.getReorderLevel()
          || reorderQuantity != product.getReorderQuantity()) {
        throw new ProductRecalledException(sku);
      }
      product.setName(name);
    } else {
      product.setName(name);
      int before = product.getStock();
      product.setStock(stock);
      if (before != stock) {
        moved(product, Kind.CORRECTED, before, 0, by);
      }
      product.setReorderLevel(reorderLevel);
      product.setReorderQuantity(reorderQuantity);
    }
    LOG.info("[inventory] saved {} stock={} reorderLevel={} reorderQuantity={}", sku, stock, reorderLevel, reorderQuantity);
    return view(product, reservedBySku().getOrDefault(sku, 0));
  }

  /**
   * Changes the stock by {@code delta} (a stock count's correction), never below 0, as a CORRECTED movement
   * with {@code reference}. Returns the new stock. A recalled product is left alone (its stock is quarantined).
   */
  @Transactional
  public int adjust(String sku, int delta, String reference) {
    ProductEntity product = products.findForUpdate(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (product.isRecalled() || delta == 0) {
      return product.getStock();
    }
    int before = product.getStock();
    product.setStock(Math.max(0, before + delta));
    moved(product, Kind.CORRECTED, before, 0, reference);
    LOG.info("[inventory] {} corrected by {}: {} -> {} ({})", sku, delta, before, product.getStock(), reference);
    return product.getStock();
  }

  @Transactional(readOnly = true)
  public ProductView product(String sku) {
    ProductEntity product = products.findById(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    return view(product, reservedBySku().getOrDefault(sku, 0));
  }

  @Transactional(readOnly = true)
  public List<ProductView> products() {
    Map<String, Integer> reserved = reservedBySku();
    return products.findAllByOrderBySkuAsc().stream()
        .map(p -> view(p, reserved.getOrDefault(p.getSku(), 0)))
        .toList();
  }

  @Transactional(readOnly = true)
  public List<ReservationView> reservations(String orderId) {
    return reservations.findByOrderIdOrderByLineNoAsc(orderId).stream()
        .map(r -> new ReservationView(r.getLineNo(), r.getSku(), r.getQuantity(), r.getStatus(), r.getReason()))
        .toList();
  }

  private Map<String, Integer> reservedBySku() {
    Map<String, Integer> result = new HashMap<>();
    for (Object[] row : reservations.sumReservedBySku()) {
      result.put((String) row[0], ((Number) row[1]).intValue());
    }
    return result;
  }

  private static ProductView view(ProductEntity p, int reserved) {
    String status;
    if (p.isRecalled()) status = "RECALLED";
    else if (p.isRestockRequested()) status = "RESTOCKING";
    else if (p.getStock() == 0) status = p.isDiscontinued() ? "DISCONTINUED" : "OUT_OF_STOCK";
    else if (p.getStock() <= p.getReorderLevel()) status = "LOW";
    else status = "OK";
    return new ProductView(p.getSku(), p.getName(), p.getStock(), reserved, p.getReorderLevel(),
        p.getReorderQuantity(), p.isRestockRequested(), status, p.getQuarantined());
  }
}
