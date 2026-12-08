package com.example.orders.recall;

import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Product recalls. The API creates the recall; recall-process does the rest through the job
 * workers. Every method a worker calls is idempotent, because Camunda delivers each job at
 * least once.
 */
@Service
public class RecallService {

  private static final Logger LOG = LoggerFactory.getLogger(RecallService.class);

  private final RecallRepository repository;
  private final RecallNoticeRepository notices;
  private final InventoryService inventory;
  private final OrderService orders;
  private final ReturnService returns;

  public RecallService(RecallRepository repository, RecallNoticeRepository notices,
      InventoryService inventory, OrderService orders, ReturnService returns) {
    this.repository = repository;
    this.notices = notices;
    this.inventory = inventory;
    this.orders = orders;
    this.returns = returns;
  }

  /** A recall as shown in the API and dashboard. */
  public record RecallView(String recallId, String sku, String productName, String reason,
      String status, Long processInstanceKey, Integer quarantinedUnits, List<String> stoppedOrders,
      Integer deliveredOrders, List<NoticeView> notices, Instant createdAt, Instant completedAt) {}

  /** One recall notice; {@code returnStatus} is the free return's current status. */
  public record NoticeView(String orderId, String customerEmail, String returnId,
      String returnStatus, Instant sentAt) {}

  /** What "Send recall notice" did for one order; {@code freeReturn} may still need its process. */
  public record Notice(String orderId, String customerEmail, ReturnEntity freeReturn) {}

  /**
   * Marks the product as recalled (no more sales, no restocks) and stores the recall.
   *
   * @throws com.example.orders.inventory.ProductNotFoundException if the SKU is unknown
   * @throws RecallConflictException if the product was recalled already
   */
  @Transactional
  public RecallEntity create(String sku, String reason) {
    String productName = inventory.product(sku).name(); // 404 if unknown
    if (!inventory.markRecalled(sku)) { // locks the product row: two recalls can't both pass
      throw new RecallConflictException("Product " + sku + " was already recalled.");
    }
    String recallId = "RC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    RecallEntity recall = repository.save(new RecallEntity(recallId, sku, productName, reason));
    LOG.info("[recall] {} created for {} ({})", recallId, sku, reason);
    return recall;
  }

  /** Starting recall-process failed: forget the recall, so it can be requested again. */
  @Transactional
  public void abort(String recallId) {
    repository.findById(recallId).ifPresent(recall -> {
      inventory.unmarkRecalled(recall.getSku());
      repository.delete(recall);
    });
  }

  @Transactional
  public void attachProcess(String recallId, long processInstanceKey) {
    RecallEntity recall = get(recallId);
    if (recall.getProcessInstanceKey() == null) {
      recall.setProcessInstanceKey(processInstanceKey);
    }
  }

  @Transactional(readOnly = true)
  public RecallEntity get(String recallId) {
    return repository.findById(recallId).orElseThrow(() -> new RecallNotFoundException(recallId));
  }

  /** "Quarantine shelf stock": moves the units on the shelf to quarantine, once. */
  @Transactional
  public int quarantine(String recallId) {
    RecallEntity recall = repository.findForUpdate(recallId)
        .orElseThrow(() -> new RecallNotFoundException(recallId));
    if (recall.getQuarantinedUnits() == null) {
      recall.setQuarantinedUnits(inventory.quarantineShelfStock(recall.getSku()));
    }
    return recall.getQuarantinedUnits();
  }

  /** "Find delivered orders": delivered (COMPLETED) orders that contain the recalled SKU. */
  @Transactional
  public List<String> deliveredOrders(String recallId) {
    RecallEntity recall = get(recallId);
    List<String> delivered = new ArrayList<>();
    for (String orderId : inventory.ordersThatShipped(recall.getSku())) {
      if (orders.get(orderId).getStatus() == OrderStatus.COMPLETED) {
        delivered.add(orderId);
      }
    }
    recall.setDeliveredOrders(delivered.size());
    LOG.info("[recall] {}: {} delivered orders contain {}", recallId, delivered.size(), recall.getSku());
    return delivered;
  }

  /**
   * "Send recall notice, open free return" for one delivered order. A retried job finds the
   * notice of the first attempt and doesn't send it again.
   */
  @Transactional
  public Notice notifyCustomer(String recallId, String orderId) {
    RecallEntity recall = get(recallId);
    var earlier = notices.findById(RecallNoticeEntity.id(recallId, orderId));
    if (earlier.isPresent()) {
      RecallNoticeEntity n = earlier.get();
      return new Notice(orderId, n.getCustomerEmail(), n.getReturnId() == null ? null : returns.get(n.getReturnId()));
    }
    OrderEntity order = orders.get(orderId);
    ReturnEntity freeReturn = returns.openForRecall(orderId, recallId); // null if it has another return
    notices.save(new RecallNoticeEntity(recallId, orderId, order.getCustomerEmail(),
        freeReturn == null ? null : freeReturn.getReturnId()));
    // In a real app: send the email here (with the notice id as deduplication id)
    LOG.info("[recall] notice to={} order={}: \"{} ({}) was recalled: {}. {}\"", order.getCustomerEmail(),
        orderId, recall.getProductName(), recall.getSku(), recall.getReason(),
        freeReturn == null ? "Please contact us about your earlier return."
            : "Send it back for free with return " + freeReturn.getReturnId() + "; you get a full refund.");
    return new Notice(orderId, order.getCustomerEmail(), freeReturn);
  }

  /** "Close recall". */
  @Transactional
  public void close(String recallId) {
    RecallEntity recall = get(recallId);
    if (!RecallEntity.COMPLETED.equals(recall.getStatus())) {
      recall.setStatus(RecallEntity.COMPLETED);
      recall.setCompletedAt(Instant.now());
    }
  }

  @Transactional(readOnly = true)
  public List<RecallView> recalls() {
    return repository.findAllByOrderByCreatedAtDesc().stream().map(this::view).toList();
  }

  @Transactional(readOnly = true)
  public RecallView recall(String recallId) {
    return view(get(recallId));
  }

  private RecallView view(RecallEntity r) {
    List<NoticeView> sent = notices.findByRecallIdOrderBySentAtAsc(r.getRecallId()).stream()
        .map(n -> new NoticeView(n.getOrderId(), n.getCustomerEmail(), n.getReturnId(),
            n.getReturnId() == null ? null : returns.get(n.getReturnId()).getStatus().name(),
            n.getSentAt()))
        .toList();
    return new RecallView(r.getRecallId(), r.getSku(), r.getProductName(), r.getReason(),
        r.getStatus(), r.getProcessInstanceKey(), r.getQuarantinedUnits(),
        orders.stoppedByRecall(r.getSku()), r.getDeliveredOrders(), sent, r.getCreatedAt(),
        r.getCompletedAt());
  }
}
