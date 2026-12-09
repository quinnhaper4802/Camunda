package com.example.orders.ops;

import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.process.MigrationPlanner;
import com.example.orders.process.OpsProcessService;
import com.example.orders.process.OpsProcessService.Moved;
import com.example.orders.process.OpsProcessService.Situation;
import io.camunda.client.api.command.ClientException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/**
 * Operator repairs on running orders, and moving instances to the newest process version.
 * Which repairs an order offers depends on where its process instance is right now; every
 * repair and migration is written to the operator log (who, what, when).
 */
@Service
public class RepairService {

  private static final Logger LOG = LoggerFactory.getLogger(RepairService.class);

  public static final String MOVE_TO_LATEST = "MOVE_TO_LATEST";
  public static final String RETRY_SHIPPING = "RETRY_SHIPPING";
  public static final String SHIP_MANUALLY = "SHIP_MANUALLY";
  public static final String RERUN_AI_REVIEW = "RERUN_AI_REVIEW";
  /** Logged for each instance a bulk migration moved. */
  public static final String MIGRATED = "MIGRATED";

  private final OpsProcessService ops;
  private final OrderService orders;
  private final OrderRepository orderRepository;
  private final InventoryService inventory;
  private final RepairRepository log;

  public RepairService(OpsProcessService ops, OrderService orders, OrderRepository orderRepository,
      InventoryService inventory, RepairRepository log) {
    this.ops = ops;
    this.orders = orders;
    this.orderRepository = orderRepository;
    this.inventory = inventory;
    this.log = log;
  }

  public record Option(String action, String label, String description) {}

  public record LogEntry(String repairId, String orderId, String processId, long processInstanceKey,
      String action, String detail, String operator, Instant createdAt) {
    static LogEntry of(RepairEntity r) {
      return new LogEntry(r.getRepairId(), r.getOrderId(), r.getProcessId(), r.getProcessInstanceKey(),
          r.getAction(), r.getDetail(), r.getOperator(), r.getCreatedAt());
    }
  }

  /** What the order's repair box shows. */
  public record RepairView(Long processInstanceKey, Integer version, Integer latestVersion, String processState,
      Long shippingInstanceKey, String incident, List<Option> options, List<LogEntry> history, String note) {}

  public record Refusal(long processInstanceKey, String orderId, String reason) {}

  public record MigrationReport(String processId, int fromVersion, int toVersion, int moved,
      List<Refusal> refused, long stillRunning) {}

  /**
   * The repairs that fit where the order's instance is now. Pure function of the situation, so
   * the rules can be tested without Camunda.
   */
  public static List<Option> options(Situation s, boolean orderEnded, boolean approvalDecided) {
    List<Option> options = new ArrayList<>();
    if (!s.active() || orderEnded) {
      return options;
    }
    if (s.incidentKey() != null) {
      options.add(new Option(RETRY_SHIPPING, "Retry shipping",
          "Turns the outage off, gives the job its retries back and resolves the incident"));
    }
    if (s.shipTaskElementKey() != null) {
      options.add(new Option(SHIP_MANUALLY, "Ship by hand, skip \"Ship order\"",
          "Modification: ends \"Ship order\" and starts \"Wait for delivery confirmation\" with a manual tracking number"));
    }
    if (s.approvalElementKey() != null && !approvalDecided) {
      options.add(new Option(RERUN_AI_REVIEW, "Re-run AI risk review",
          "Modification: closes the open approval and runs the AI review again, which reopens the approval"));
    }
    if (s.version() < s.latestVersion()) {
      options.add(new Option(MOVE_TO_LATEST, "Move to version " + s.latestVersion(),
          "Migration: the order continues on the newest order-process (it runs on version " + s.version() + ")"));
    }
    return options;
  }

  public RepairView view(String orderId) {
    OrderEntity order = orders.get(orderId);
    List<LogEntry> history = log.findByOrderIdOrderByCreatedAtDesc(orderId).stream().map(LogEntry::of).toList();
    if (order.getProcessInstanceKey() == null) {
      return new RepairView(null, null, null, null, null, null, List.of(), history,
          "The order has no process instance yet.");
    }
    try {
      Situation s = ops.situation(order.getProcessInstanceKey());
      return new RepairView(s.processInstanceKey(), s.version(), s.latestVersion(), s.state(),
          s.shippingInstanceKey(), s.incidentMessage(),
          options(s, order.getStatus().isFinal(), !order.getApprovalDecidedBy().isEmpty()), history, null);
    } catch (ClientException e) {
      return new RepairView(order.getProcessInstanceKey(), null, null, null, null, null, List.of(), history,
          "Camunda could not tell where the order is yet: " + MigrationPlanner.reason(e.getMessage()));
    }
  }

  /**
   * Carries out one repair on an order.
   *
   * @throws OpsConflictException if the repair doesn't fit where the order is (or Camunda refused it)
   */
  public LogEntry repair(String orderId, String action, String operator) {
    OrderEntity order = orders.get(orderId);
    if (order.getProcessInstanceKey() == null) {
      throw new OpsConflictException("Order " + orderId + " has no process instance yet.");
    }
    if (order.getStatus().isFinal()) {
      throw new OpsConflictException("Order " + orderId + " has ended (" + order.getStatus() + "): nothing to repair.");
    }
    Situation s = ops.situation(order.getProcessInstanceKey());
    boolean offered = options(s, false, !order.getApprovalDecidedBy().isEmpty()).stream()
        .anyMatch(o -> o.action().equals(action));
    if (!offered) {
      throw new OpsConflictException(whyNot(action, s));
    }
    String detail;
    String processId = "order-process";
    long instance = s.processInstanceKey();
    try {
      switch (action) {
        case RETRY_SHIPPING -> {
          ops.retryShipping(s);
          detail = "Turned the outage off, gave \"Ship order\" 3 retries and resolved the incident (was: "
              + s.incidentMessage() + ")";
          processId = "shipping-process";
          instance = s.shippingInstanceKey();
        }
        case SHIP_MANUALLY -> {
          String tracking = "MANUAL-" + ThreadLocalRandom.current().nextInt(100_000, 999_999);
          ops.skipShipping(s, tracking);
          orders.recordShipment(orderId, tracking);
          inventory.commit(orderId); // the goods left the warehouse
          detail = "Skipped \"Ship order\", now waiting for delivery; tracking " + tracking + " entered by hand";
          processId = "shipping-process";
          instance = s.shippingInstanceKey();
        }
        case RERUN_AI_REVIEW -> {
          ops.rerunAiReview(s);
          detail = "Closed the open approval and ran the AI risk review again";
        }
        case MOVE_TO_LATEST -> {
          Moved moved = ops.migrateToLatest(s.processInstanceKey());
          if (!moved.ok()) {
            throw new OpsConflictException("Camunda can't move this order to version " + moved.toVersion() + ": "
                + moved.refusal());
          }
          detail = "Moved from version " + moved.fromVersion() + " to " + moved.toVersion();
        }
        default -> throw new OpsConflictException("Unknown repair " + action + ".");
      }
    } catch (ClientException e) {
      if (e.getMessage() != null && e.getMessage().contains("rejected")) {
        throw new OpsConflictException("Camunda refused the repair: " + MigrationPlanner.reason(e.getMessage()));
      }
      throw e;
    }
    RepairEntity entry = log.save(new RepairEntity(newId(), orderId, processId, instance, action, detail, operator));
    LOG.info("[repair] order={} {} by {}: {}", orderId, action, operator, detail);
    return LogEntry.of(entry);
  }

  /** Moves up to limit running instances of one version to the newest version, and logs each move. */
  public MigrationReport migrate(String processId, int fromVersion, int limit, String operator) {
    if (!OpsProcessService.PROCESSES.contains(processId)) {
      throw new OpsConflictException("Unknown process " + processId + ".");
    }
    List<Moved> results = ops.migrateVersion(processId, fromVersion, limit);
    int moved = 0;
    int toVersion = fromVersion;
    List<Refusal> refused = new ArrayList<>();
    for (Moved m : results) {
      toVersion = m.toVersion();
      String orderId = "order-process".equals(processId)
          ? orderRepository.findOrderIdByProcessInstanceKey(m.processInstanceKey()).orElse(null) : null;
      if (m.ok()) {
        moved++;
        log.save(new RepairEntity(newId(), orderId, processId, m.processInstanceKey(), MIGRATED,
            "Moved from version " + m.fromVersion() + " to " + m.toVersion(), operator));
      } else {
        refused.add(new Refusal(m.processInstanceKey(), orderId, m.refusal()));
      }
    }
    LOG.info("[migration] {} v{} -> v{} by {}: {} moved, {} refused", processId, fromVersion, toVersion, operator,
        moved, refused.size());
    return new MigrationReport(processId, fromVersion, toVersion, moved, refused,
        ops.running(processId, fromVersion));
  }

  public List<LogEntry> latest(int limit) {
    return log.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit)).stream().map(LogEntry::of).toList();
  }

  /** Why a repair isn't offered right now. */
  static String whyNot(String action, Situation s) {
    return switch (action) {
      case RETRY_SHIPPING -> "\"Ship order\" has no incident to retry.";
      case SHIP_MANUALLY -> "The order is not at \"Ship order\".";
      case RERUN_AI_REVIEW -> s.approvalElementKey() == null
          ? "The order is not waiting for approval."
          : "An approver already decided a round: re-running the review would throw that decision away.";
      case MOVE_TO_LATEST -> "The order already runs on the newest version (" + s.latestVersion() + ").";
      default -> "Unknown repair " + action + ".";
    };
  }

  private static String newId() {
    return "REP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
  }
}
