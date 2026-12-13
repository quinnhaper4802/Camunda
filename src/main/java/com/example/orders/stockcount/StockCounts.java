package com.example.orders.stockcount;

import com.example.orders.inventory.InventoryService;
import com.example.orders.stockcount.StockCountEntity.Status;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The data of stock-count: which shelves, what was counted, the differences and the corrections. */
@Service
public class StockCounts {

  public static final int MAX_SKUS = 50;

  public record Line(String sku, String name, Integer books, Integer counted, Integer difference, String countedBy,
      Instant countedAt, boolean corrected, int stockNow) {}

  public record Count(String countId, Status status, Long processInstanceKey, String startedBy, String decidedBy,
      Instant createdAt, Instant updatedAt, int counted, int differences, boolean needsApproval, List<Line> lines) {}

  /** What "Compare with the books" found. */
  public record Comparison(boolean anyDifference, boolean needsApproval, List<Map<String, Object>> differences) {}

  private final StockCountRepository counts;
  private final StockCountLineRepository lines;
  private final InventoryService inventory;
  private final Clock clock;
  private final int approveFrom;

  @Autowired
  public StockCounts(StockCountRepository counts, StockCountLineRepository lines, InventoryService inventory,
      @Value("${app.stock-count.approve-from:5}") int approveFrom) {
    this(counts, lines, inventory, Clock.systemUTC(), approveFrom);
  }

  StockCounts(StockCountRepository counts, StockCountLineRepository lines, InventoryService inventory, Clock clock, int approveFrom) {
    this.counts = counts;
    this.lines = lines;
    this.inventory = inventory;
    this.clock = clock;
    this.approveFrom = approveFrom;
  }

  /** 400 for no products or too many, 404 for one the shop doesn't know. Empty list: every product that isn't recalled. */
  @Transactional
  public Count create(List<String> skus, String by) {
    List<String> wanted = skus == null || skus.isEmpty()
        ? inventory.products().stream().filter(p -> !"RECALLED".equals(String.valueOf(p.status()))).map(InventoryService.ProductView::sku).toList()
        : List.copyOf(new LinkedHashSet<>(skus.stream().map(String::strip).toList()));
    if (wanted.isEmpty() || wanted.size() > MAX_SKUS) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A count has 1 to " + MAX_SKUS + " products");
    }
    wanted.forEach(inventory::product); // 404 for an unknown SKU
    String id = "CNT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    counts.save(new StockCountEntity(id, by, clock.instant()));
    wanted.forEach(sku -> lines.save(new StockCountLineEntity(id, sku)));
    return get(id);
  }

  @Transactional
  public void started(String countId, long key) {
    entity(countId).started(key);
  }

  @Transactional
  public void notStarted(String countId) {
    lines.deleteAll(lines.findByCountIdOrderBySkuAsc(countId));
    counts.deleteById(countId);
  }

  /** Writes down a shelf with the stock the app has right now; 409 when the count isn't counting or the shelf was done. */
  @Transactional
  public Line count(String countId, String sku, int counted, String by) {
    StockCountEntity c = entity(countId);
    if (c.getStatus() != Status.COUNTING) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Count " + countId + " is " + c.getStatus().name().toLowerCase().replace('_', ' '));
    }
    StockCountLineEntity line = lines.findByCountIdAndSku(countId, sku)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, sku + " is not part of count " + countId));
    if (line.getCounted() != null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, sku + " was counted already (" + line.getCounted() + ")");
    }
    line.counted(inventory.product(sku).stock(), counted, by, clock.instant());
    return line(line);
  }

  /** Undoes {@link #count} when Camunda didn't take the task's completion. */
  @Transactional
  public void uncount(String countId, String sku) {
    lines.findByCountIdAndSku(countId, sku).ifPresent(StockCountLineEntity::clear);
  }

  /** Differences of at least {@code approve-from} units (up or down) need a manager. */
  @Transactional
  public Comparison compare(String countId) {
    List<StockCountLineEntity> all = lines.findByCountIdOrderBySkuAsc(countId);
    List<Map<String, Object>> diffs = all.stream().filter(l -> l.difference() != null && l.difference() != 0)
        .map(l -> Map.<String, Object>of("sku", l.getSku(), "books", l.getBooks(), "counted", l.getCounted(), "difference", l.difference()))
        .toList();
    boolean needsApproval = diffs.stream().anyMatch(d -> Math.abs((Integer) d.get("difference")) >= approveFrom);
    entity(countId).status(diffs.isEmpty() ? Status.MATCHED : needsApproval ? Status.WAITING_APPROVAL : Status.CORRECTING, clock.instant());
    return new Comparison(!diffs.isEmpty(), needsApproval, diffs);
  }

  /** 409 unless it waits for a manager. */
  @Transactional
  public void deciding(String countId, String by) {
    StockCountEntity c = entity(countId);
    if (c.getStatus() != Status.WAITING_APPROVAL) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Count " + countId + " is not waiting for approval");
    }
    c.decidedBy(by);
  }

  /** Applies each difference once, to the stock as it is now (orders may have moved it since the count). */
  @Transactional
  public int correct(String countId) {
    int n = 0;
    for (StockCountLineEntity l : lines.findByCountIdOrderBySkuAsc(countId)) {
      if (!l.isCorrected() && l.difference() != null && l.difference() != 0) {
        inventory.adjust(l.getSku(), l.difference(), countId);
        l.corrected();
        n++;
      }
    }
    entity(countId).status(Status.CORRECTED, clock.instant());
    return n;
  }

  @Transactional
  public void ended(String countId, Status status) {
    entity(countId).status(status, clock.instant());
  }

  @Transactional(readOnly = true)
  public Count get(String countId) {
    return count(entity(countId), lines.findByCountIdOrderBySkuAsc(countId));
  }

  @Transactional(readOnly = true)
  public List<Count> latest(int limit) {
    List<StockCountEntity> found = counts.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit));
    Map<String, List<StockCountLineEntity>> byCount = lines.findByCountIdIn(found.stream().map(StockCountEntity::getCountId).toList())
        .stream().collect(Collectors.groupingBy(StockCountLineEntity::getCountId));
    return found.stream().map(c -> count(c, byCount.getOrDefault(c.getCountId(), List.of()))).toList();
  }

  private Count count(StockCountEntity c, List<StockCountLineEntity> ls) {
    List<Line> view = ls.stream().sorted(java.util.Comparator.comparing(StockCountLineEntity::getSku)).map(this::line).toList();
    return new Count(c.getCountId(), c.getStatus(), c.getProcessInstanceKey(), c.getStartedBy(), c.getDecidedBy(), c.getCreatedAt(),
        c.getUpdatedAt(), (int) view.stream().filter(l -> l.counted() != null).count(),
        (int) view.stream().filter(l -> l.difference() != null && l.difference() != 0).count(),
        view.stream().anyMatch(l -> l.difference() != null && Math.abs(l.difference()) >= approveFrom), view);
  }

  private Line line(StockCountLineEntity l) {
    InventoryService.ProductView p = inventory.product(l.getSku());
    return new Line(l.getSku(), p.name(), l.getBooks(), l.getCounted(), l.difference(), l.getCountedBy(), l.getCountedAt(),
        l.isCorrected(), p.stock());
  }

  private StockCountEntity entity(String countId) {
    return counts.findById(countId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No stock count " + countId));
  }
}
