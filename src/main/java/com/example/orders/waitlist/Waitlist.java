package com.example.orders.waitlist;

import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.inventory.ProductRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The back-in-stock waitlist: who waits for which product. The waiting itself is waitlist-process. */
@Service
public class Waitlist {

  public static final String WAITING = "WAITING";
  public static final String NOTIFIED = "NOTIFIED";
  public static final String EXPIRED = "EXPIRED";
  public static final String LEFT = "LEFT";
  static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]{2,}");

  public record Entry(String waitlistId, String sku, String productName, String customerEmail, String status,
      Instant createdAt, Instant waitUntil, Long processInstanceKey, Instant backInStockAt, Integer stockWhenBack,
      Instant endedAt, String lastNotification) {}

  public record Waiting(String sku, String name, int stock, long waiting) {}

  public record Overview(long waiting, List<Waiting> products, List<Entry> entries) {}

  private final WaitlistRepository entries;
  private final ProductRepository products;

  public Waitlist(WaitlistRepository entries, ProductRepository products) {
    this.entries = entries;
    this.products = products;
  }

  /** Puts the customer on the list; the caller starts the process. */
  @Transactional
  public Entry join(String sku, String email, int days) {
    String address = email == null ? "" : email.strip();
    if (!EMAIL.matcher(address).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give the customer's e-mail address.");
    }
    ProductEntity product = products.findById(sku).orElseThrow(() -> new ProductNotFoundException(sku));
    if (product.isDiscontinued()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, sku + " is discontinued: it won't come back.");
    }
    if (available(product)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          sku + " is in stock (" + product.getStock() + "): it can be ordered now.");
    }
    if (entries.existsBySkuAndCustomerEmailIgnoreCaseAndStatus(sku, address, WAITING)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, address + " is waiting for " + sku + " already.");
    }
    WaitlistEntryEntity e = entries.save(new WaitlistEntryEntity(
        "WL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT),
        sku, address, Instant.now().plus(Duration.ofDays(days))));
    return entry(e, product);
  }

  @Transactional
  public void started(String waitlistId, long processInstanceKey) {
    find(waitlistId).started(processInstanceKey);
  }

  /** The entry could not be started in Camunda: it is taken off the list again. */
  @Transactional
  public void notStarted(String waitlistId) {
    entries.deleteById(waitlistId);
  }

  /** The customer wants to leave: only while waiting. */
  @Transactional(readOnly = true)
  public void checkLeaving(String waitlistId) {
    WaitlistEntryEntity e = find(waitlistId);
    if (!WAITING.equals(e.getStatus())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          waitlistId + " is " + e.getStatus().toLowerCase(Locale.ROOT) + ", not waiting.");
    }
    if (e.getProcessInstanceKey() == null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, waitlistId + " has no process instance yet.");
    }
  }

  /** The entries whose product can be sold again, oldest first, with the stock now. */
  @Transactional(readOnly = true)
  public List<Map.Entry<WaitlistEntryEntity, Integer>> backInStock() {
    List<WaitlistEntryEntity> waiting =
        entries.findByStatusAndBackInStockAtIsNullAndProcessInstanceKeyIsNotNullOrderByCreatedAtAsc(WAITING);
    if (waiting.isEmpty()) {
      return List.of();
    }
    Map<String, ProductEntity> bySku = bySku(waiting.stream().map(WaitlistEntryEntity::getSku));
    return waiting.stream().filter(e -> bySku.containsKey(e.getSku()) && available(bySku.get(e.getSku())))
        .map(e -> Map.entry(e, bySku.get(e.getSku()).getStock())).toList();
  }

  /** ProductBackInStock was published for the entry: it isn't published again. */
  @Transactional
  public void toldCamunda(String waitlistId, int stock) {
    find(waitlistId).backInStock(stock);
  }

  /** Called by the waitlist-notify job: the template says how the wait ended, if it did. */
  @Transactional
  public Entry notified(String waitlistId, String template) {
    WaitlistEntryEntity e = find(waitlistId);
    e.notified(template, switch (template) {
      case "BACK_IN_STOCK" -> NOTIFIED;
      case "WAITLIST_EXPIRED" -> EXPIRED;
      case "WAITLIST_LEFT" -> LEFT;
      default -> null;
    });
    return entry(e, products.findById(e.getSku()).orElse(null));
  }

  @Transactional(readOnly = true)
  public Entry get(String waitlistId) {
    WaitlistEntryEntity e = find(waitlistId);
    return entry(e, products.findById(e.getSku()).orElse(null));
  }

  /** The products customers wait for, most wanted first, and the latest entries (filtered). */
  @Transactional(readOnly = true)
  public Overview overview(String sku, String status, int limit) {
    var page = PageRequest.of(0, limit);
    List<WaitlistEntryEntity> latest = sku != null && status != null ? entries.findBySkuAndStatusOrderByCreatedAtDesc(sku, status, page)
        : sku != null ? entries.findBySkuOrderByCreatedAtDesc(sku, page)
        : status != null ? entries.findByStatusOrderByCreatedAtDesc(status, page)
        : entries.findAllByOrderByCreatedAtDesc(page);
    List<Object[]> counts = entries.waitingPerSku();
    Map<String, ProductEntity> bySku = bySku(Stream.concat(counts.stream().map(r -> (String) r[0]),
        latest.stream().map(WaitlistEntryEntity::getSku)));
    List<Waiting> waiting = counts.stream().map(r -> {
      ProductEntity p = bySku.get((String) r[0]);
      return new Waiting((String) r[0], p == null ? null : p.getName(), p == null ? 0 : p.getStock(), ((Number) r[1]).longValue());
    }).toList();
    return new Overview(waiting.stream().mapToLong(Waiting::waiting).sum(), waiting,
        latest.stream().map(e -> entry(e, bySku.get(e.getSku()))).toList());
  }

  /** Can be sold: in stock and not recalled. */
  static boolean available(ProductEntity p) {
    return p.getStock() > 0 && !p.isRecalled();
  }

  private Map<String, ProductEntity> bySku(Stream<String> skus) {
    return products.findAllById(skus.distinct().toList()).stream()
        .collect(Collectors.toMap(ProductEntity::getSku, Function.identity()));
  }

  private WaitlistEntryEntity find(String waitlistId) {
    return entries.findById(waitlistId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No waitlist entry " + waitlistId + "."));
  }

  private static Entry entry(WaitlistEntryEntity e, ProductEntity p) {
    return new Entry(e.getWaitlistId(), e.getSku(), p == null ? null : p.getName(), e.getCustomerEmail(), e.getStatus(),
        e.getCreatedAt(), e.getWaitUntil(), e.getProcessInstanceKey(), e.getBackInStockAt(), e.getStockWhenBack(),
        e.getEndedAt(), e.getLastNotification());
  }
}
