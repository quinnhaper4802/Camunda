package com.example.orders.suppliers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Requests for quotes and the suppliers' answers. Every step is idempotent (Camunda may deliver a
 * job twice), and the RFQ row is locked while it changes, so an answer that arrives while the
 * quotes are being collected is either counted or marked late, never lost.
 */
@Service
public class QuoteService {

  private static final Logger LOG = LoggerFactory.getLogger(QuoteService.class);

  /** One supplier's quote as the process sees it ("quotes" variable). */
  public record Quote(String supplier, String supplierName, BigDecimal unitPrice, BigDecimal total,
      long leadTimeSeconds, String leadTime) {

    public Map<String, Object> toVariables() {
      Map<String, Object> m = new HashMap<>();
      m.put("supplier", supplier);
      m.put("supplierName", supplierName);
      m.put("unitPrice", unitPrice.doubleValue());
      m.put("total", total.doubleValue());
      m.put("leadTimeSeconds", leadTimeSeconds);
      m.put("leadTime", leadTime);
      return m;
    }
  }

  /** Result of a supplier's answer: whether it came in time to count. */
  public record Answer(boolean onTime, RfqView rfq) {}

  public record QuoteView(String supplier, String supplierName, String status, BigDecimal unitPrice,
      BigDecimal total, Long leadTimeSeconds, Instant requestedAt, Instant answeredAt) {}

  public record RfqView(String rfqId, String sku, int quantity, String status, int quotesNeeded,
      String strategy, String reason, String chosenSupplier, String purchaseOrderId,
      Instant createdAt, Instant closedAt, List<QuoteView> quotes) {}

  private final RfqRepository rfqs;
  private final QuoteRepository quotes;

  public QuoteService(RfqRepository rfqs, QuoteRepository quotes) {
    this.rfqs = rfqs;
    this.quotes = quotes;
  }

  /** "Plan restock": opens the RFQ (a retried job finds it open already). */
  @Transactional
  public RfqEntity open(String rfqId, String sku, int quantity, int quotesNeeded) {
    return rfqs.findById(rfqId).orElseGet(() -> rfqs.save(new RfqEntity(rfqId, sku, quantity, quotesNeeded)));
  }

  /**
   * "Request quote": records that the supplier was asked.
   *
   * @return false if it was asked already (retried job): don't ask a second time
   */
  @Transactional
  public boolean request(String rfqId, String supplier) {
    rfqs.findForUpdate(rfqId).orElseThrow(() -> new RfqNotFoundException("Request for quotes " + rfqId + " not found."));
    if (quotes.findByRfqIdAndSupplier(rfqId, supplier).isPresent()) {
      return false;
    }
    quotes.save(new QuoteEntity(rfqId, supplier));
    return true;
  }

  /**
   * A supplier answers. In time (the quotes weren't collected yet): ANSWERED, and the caller tells
   * the process. Too late: LATE, kept for the record but not used.
   *
   * @throws RfqNotFoundException unknown RFQ, or this supplier wasn't asked
   * @throws QuoteConflictException the supplier already answered
   */
  @Transactional
  public Answer answer(String rfqId, String supplierId, BigDecimal unitPrice, Duration leadTime) {
    RfqEntity rfq = rfqs.findForUpdate(rfqId)
        .orElseThrow(() -> new RfqNotFoundException("Request for quotes " + rfqId + " not found."));
    String supplier = Supplier.byId(supplierId).map(Supplier::id).orElse(supplierId);
    QuoteEntity quote = quotes.findByRfqIdAndSupplier(rfqId, supplier)
        .orElseThrow(() -> new RfqNotFoundException("Supplier " + supplierId + " was not asked in " + rfqId + "."));
    boolean onTime = switch (quote.getStatus()) {
      case QuoteEntity.REQUESTED -> true;
      case QuoteEntity.NO_ANSWER -> false;
      default -> throw new QuoteConflictException(supplier + " already answered " + rfqId + ".");
    };
    quote.answer(unitPrice.setScale(2, RoundingMode.HALF_UP), leadTime.toSeconds(),
        onTime ? QuoteEntity.ANSWERED : QuoteEntity.LATE);
    LOG.info("[quotes] {} answered {}: {} EUR/unit, delivery {} ({})", supplier, rfqId, unitPrice,
        leadTime, onTime ? "in time" : "too late");
    return new Answer(onTime, view(rfq));
  }

  /**
   * "Collect quotes": closes the RFQ. Suppliers that haven't answered become NO_ANSWER.
   *
   * @return the quotes that arrived in time
   */
  @Transactional
  public List<Quote> collect(String rfqId) {
    RfqEntity rfq = rfqs.findForUpdate(rfqId)
        .orElseThrow(() -> new RfqNotFoundException("Request for quotes " + rfqId + " not found."));
    rfq.close();
    List<Quote> result = new java.util.ArrayList<>();
    for (QuoteEntity q : quotes.findByRfqIdOrderByIdAsc(rfqId)) {
      switch (q.getStatus()) {
        case QuoteEntity.REQUESTED -> q.setStatus(QuoteEntity.NO_ANSWER);
        case QuoteEntity.ANSWERED, QuoteEntity.ACCEPTED, QuoteEntity.NOT_CHOSEN -> result.add(toQuote(q, rfq.getQuantity()));
        default -> { } // NO_ANSWER, LATE: not used
      }
    }
    LOG.info("[quotes] {} closed with {} quote(s)", rfqId, result.size());
    return result;
  }

  /**
   * "Create purchase order": the chosen quote wins, the other answers are NOT_CHOSEN.
   *
   * @return the purchase order id (the same one when a retried job calls this again)
   */
  @Transactional
  public String accept(String rfqId, String supplier, String strategy, String reason) {
    RfqEntity rfq = rfqs.findForUpdate(rfqId)
        .orElseThrow(() -> new RfqNotFoundException("Request for quotes " + rfqId + " not found."));
    if (rfq.getPurchaseOrderId() != null) {
      return rfq.getPurchaseOrderId();
    }
    String purchaseOrderId = "PO-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    rfq.order(supplier, strategy, reason, purchaseOrderId);
    for (QuoteEntity q : quotes.findByRfqIdOrderByIdAsc(rfqId)) {
      if (q.getSupplier().equals(supplier)) {
        q.setStatus(QuoteEntity.ACCEPTED);
      } else if (QuoteEntity.ANSWERED.equals(q.getStatus())) {
        q.setStatus(QuoteEntity.NOT_CHOSEN);
      }
    }
    return purchaseOrderId;
  }

  /** "Give up for now": nobody answered in time. */
  @Transactional
  public void noQuote(String rfqId) {
    rfqs.findById(rfqId).ifPresent(RfqEntity::noQuote);
  }

  @Transactional(readOnly = true)
  public RfqView rfq(String rfqId) {
    return view(rfqs.findById(rfqId)
        .orElseThrow(() -> new RfqNotFoundException("Request for quotes " + rfqId + " not found.")));
  }

  /** The latest requests for quotes, newest first (optionally for one SKU). */
  @Transactional(readOnly = true)
  public List<RfqView> latest(String sku, int limit) {
    List<RfqEntity> list = sku == null || sku.isBlank()
        ? rfqs.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit))
        : rfqs.findBySkuOrderByCreatedAtDesc(sku, PageRequest.of(0, limit));
    Map<String, List<QuoteEntity>> byRfq = quotes.findByRfqIdIn(list.stream().map(RfqEntity::getRfqId).toList())
        .stream().collect(Collectors.groupingBy(QuoteEntity::getRfqId));
    return list.stream().map(r -> view(r, byRfq.getOrDefault(r.getRfqId(), List.of()))).toList();
  }

  private RfqView view(RfqEntity rfq) {
    return view(rfq, quotes.findByRfqIdOrderByIdAsc(rfq.getRfqId()));
  }

  private static RfqView view(RfqEntity r, List<QuoteEntity> list) {
    List<QuoteView> quoteViews = list.stream()
        .sorted(Comparator.comparing(QuoteEntity::getSupplier))
        .map(q -> new QuoteView(q.getSupplier(), supplierName(q.getSupplier()), q.getStatus(), q.getUnitPrice(),
            q.getUnitPrice() == null ? null : q.getUnitPrice().multiply(BigDecimal.valueOf(r.getQuantity())),
            q.getLeadTimeSeconds(), q.getRequestedAt(), q.getAnsweredAt()))
        .toList();
    return new RfqView(r.getRfqId(), r.getSku(), r.getQuantity(), r.getStatus(), r.getQuotesNeeded(),
        r.getStrategy(), r.getReason(), r.getChosenSupplier(), r.getPurchaseOrderId(), r.getCreatedAt(),
        r.getClosedAt(), quoteViews);
  }

  private static Quote toQuote(QuoteEntity q, int quantity) {
    return new Quote(q.getSupplier(), supplierName(q.getSupplier()), q.getUnitPrice(),
        q.getUnitPrice().multiply(BigDecimal.valueOf(quantity)), q.getLeadTimeSeconds(),
        Duration.ofSeconds(q.getLeadTimeSeconds()).toString());
  }

  private static String supplierName(String id) {
    return Supplier.byId(id).map(Supplier::name).orElse(id);
  }
}
