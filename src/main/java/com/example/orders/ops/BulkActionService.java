package com.example.orders.ops;

import com.example.orders.ops.BulkActionEntity.Target;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.process.BatchOperations;
import com.example.orders.process.BatchOperations.Instance;
import com.example.orders.process.BatchOperations.Item;
import com.example.orders.process.BatchOperations.Status;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.response.ProcessDefinition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bulk actions on orders the operator selected, each run as Camunda batch operations:
 *
 * <ul>
 *   <li>RETRY_INCIDENTS: one batch that resolves the incidents of the orders' instances (a
 *       simulated shipping outage is switched off first, as in the single-order repair).</li>
 *   <li>MOVE_TO_LATEST: one migration batch per source version, mapping the elements both
 *       versions share, for the order instance and its running children.</li>
 * </ul>
 *
 * Orders without anything to do are reported as skipped, with the reason.
 */
@Service
public class BulkActionService {

  private static final Logger LOG = LoggerFactory.getLogger(BulkActionService.class);

  public static final String RETRY_INCIDENTS = "RETRY_INCIDENTS";
  public static final String MOVE_TO_LATEST = "MOVE_TO_LATEST";
  public static final int MAX_ORDERS = 50;
  static final String SHIPPING_PROCESS = "shipping-process";
  static final java.util.Set<String> FINISHED = java.util.Set.of("COMPLETED", "PARTIALLY_COMPLETED", "FAILED", "CANCELED");

  private final BatchOperations batches;
  private final BulkActionRepository repository;
  private final OrderRepository orders;
  private final RepairRepository log;

  public BulkActionService(BatchOperations batches, BulkActionRepository repository, OrderRepository orders,
      RepairRepository log) {
    this.batches = batches;
    this.repository = repository;
    this.orders = orders;
    this.log = log;
  }

  public record Skipped(String orderId, String reason) {}

  public record ItemView(long processInstanceKey, String orderId, String processId, String state, String error) {}

  /** A batch with its progress: state is PENDING until Camunda's search data has it. */
  public record BulkView(String batchOperationKey, String action, String label, String operator, Instant createdAt,
      String state, int total, int completed, int failed, List<ItemView> items) {}

  public record Result(List<BulkView> batches, List<Skipped> skipped) {}

  public record Candidate(String orderId, String status, long processInstanceKey, int version, int latestVersion,
      boolean outdated, boolean incident, String incidentIn) {}

  private record Planned(String orderId, Instance instance) {}

  public Result run(String action, List<String> orderIds, String operator) {
    List<Skipped> skipped = new ArrayList<>();
    List<Planned> planned = new ArrayList<>();
    Map<String, ProcessDefinition> newest = new HashMap<>();

    for (String orderId : new LinkedHashSet<>(orderIds)) {
      Optional<OrderEntity> order = orders.findById(orderId);
      if (order.isEmpty()) {
        skipped.add(new Skipped(orderId, "Unknown order."));
        continue;
      }
      if (order.get().getProcessInstanceKey() == null) {
        skipped.add(new Skipped(orderId, "The order has no process instance."));
        continue;
      }
      List<Instance> family;
      try {
        family = batches.family(order.get().getProcessInstanceKey());
      } catch (ClientException e) {
        skipped.add(new Skipped(orderId, "Camunda doesn't know the order's instance (yet)."));
        continue;
      }
      if (family.isEmpty()) {
        skipped.add(new Skipped(orderId, "The order's process isn't running any more."));
        continue;
      }
      List<Instance> picked = RETRY_INCIDENTS.equals(action)
          ? family.stream().filter(Instance::incident).toList()
          : family.stream().filter(i -> {
              ProcessDefinition latest = newest.computeIfAbsent(i.processId(), batches::latest);
              return latest != null && i.version() < latest.getVersion();
            }).toList();
      if (picked.isEmpty()) {
        skipped.add(new Skipped(orderId, RETRY_INCIDENTS.equals(action)
            ? "No open incident." : "Already on the newest version."));
        continue;
      }
      picked.forEach(i -> planned.add(new Planned(orderId, i)));
    }

    List<BulkView> created = new ArrayList<>();
    if (RETRY_INCIDENTS.equals(action) && !planned.isEmpty()) {
      for (Planned p : planned) {
        if (SHIPPING_PROCESS.equals(p.instance().processId())) {
          batches.clearSimulatedOutage(p.instance().key());
        }
      }
      String key = batches.resolveIncidents(planned.stream().map(p -> p.instance().key()).toList());
      created.add(save(key, action, "Retry incidents: " + count(planned), planned, operator));
    } else if (MOVE_TO_LATEST.equals(action)) {
      // One batch per source version: the mapping instructions depend on it
      Map<Long, List<Planned>> bySource = planned.stream().collect(Collectors.groupingBy(
          p -> p.instance().definitionKey(), LinkedHashMap::new, Collectors.toList()));
      for (List<Planned> group : bySource.values()) {
        Instance first = group.get(0).instance();
        ProcessDefinition target = newest.get(first.processId());
        List<String> mapping = batches.mapping(first.definitionKey(), target.getProcessDefinitionKey());
        if (mapping.isEmpty()) {
          group.forEach(p -> skipped.add(new Skipped(p.orderId(),
              first.processId() + " v" + first.version() + " and v" + target.getVersion() + " share no element.")));
          continue;
        }
        String key = batches.migrate(group.stream().map(p -> p.instance().key()).toList(),
            target.getProcessDefinitionKey(), mapping);
        created.add(save(key, action, first.processId() + " v" + first.version() + " → v" + target.getVersion()
            + ": " + count(group), group, operator));
      }
    }
    return new Result(created, skipped);
  }

  public List<BulkView> recent(int limit) {
    return repository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, limit)).stream().map(this::view).toList();
  }

  public BulkView get(String batchOperationKey) {
    return repository.findById(batchOperationKey).map(this::view).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.NOT_FOUND, "No bulk action " + batchOperationKey + " from this app."));
  }

  /** Orders with an open incident, or running on an older version, newest first. */
  public List<Candidate> candidates(boolean withIncident, int limit) {
    ProcessDefinition latestOrder = batches.latest("order-process");
    Map<String, ProcessDefinition> newest = new HashMap<>();
    List<Candidate> result = new ArrayList<>();
    for (Long root : batches.candidates(withIncident, limit)) {
      Optional<String> orderId = orders.findOrderIdByProcessInstanceKey(root);
      if (orderId.isEmpty()) {
        continue; // a subscription's or an E2E-only instance without an order row
      }
      List<Instance> family;
      try {
        family = batches.family(root);
      } catch (ClientException e) {
        continue;
      }
      if (family.isEmpty()) {
        continue;
      }
      Instance rootInstance = family.get(0);
      Optional<Instance> withIncidentHere = family.stream().filter(Instance::incident).findFirst();
      boolean outdated = family.stream().anyMatch(i -> {
        ProcessDefinition latest = newest.computeIfAbsent(i.processId(), batches::latest);
        return latest != null && i.version() < latest.getVersion();
      });
      String status = orders.findById(orderId.get()).map(o -> String.valueOf(o.getStatus())).orElse(null);
      result.add(new Candidate(orderId.get(), status, root, rootInstance.version(),
          latestOrder == null ? rootInstance.version() : latestOrder.getVersion(),
          outdated, withIncidentHere.isPresent(), withIncidentHere.map(Instance::processId).orElse(null)));
    }
    return result;
  }

  private BulkView save(String key, String action, String label, List<Planned> planned, String operator) {
    List<Target> targets = planned.stream()
        .map(p -> new Target(p.instance().key(), p.orderId(), p.instance().processId())).toList();
    BulkActionEntity entity = repository.save(new BulkActionEntity(key, action, label, targets, operator));
    for (Planned p : planned) {
      log.save(new RepairEntity("REP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), p.orderId(),
          p.instance().processId(), p.instance().key(), "BULK_" + action,
          "Batch operation " + key + ": " + label, operator));
    }
    LOG.info("[bulk] {} batch {} by {}: {}", action, key, operator, label);
    return view(entity);
  }

  private BulkView view(BulkActionEntity e) {
    List<Target> targets = e.getTargets();
    Status status;
    try {
      status = batches.status(e.getBatchOperationKey());
    } catch (ClientException ex) {
      status = new Status(null, null, null, null, 0, List.of());
    }
    Map<Long, Item> byKey = status.items().stream()
        .collect(Collectors.toMap(Item::processInstanceKey, Function.identity(), (a, b) -> a));
    // Camunda can report the batch finished before its items (and counters) reach the search:
    // until every instance has an item, or the batch ended a while ago, it's still running for us.
    // After that, an instance without an item had nothing to do.
    boolean allIn = targets.stream().allMatch(t -> byKey.containsKey(t.processInstanceKey()));
    boolean settled = status.endedAt() != null && status.endedAt().isBefore(Instant.now().minusSeconds(10));
    boolean over = status.state() != null && FINISHED.contains(status.state()) && (allIn || settled);
    List<ItemView> items = targets.stream().map(t -> {
      Item item = byKey.get(t.processInstanceKey());
      return new ItemView(t.processInstanceKey(), t.orderId(), t.processId(),
          item != null ? item.state() : over ? "SKIPPED" : "PENDING", item == null ? null : item.error());
    }).toList();
    int completed = (int) items.stream().filter(i -> "COMPLETED".equals(i.state())).count();
    int failed = (int) items.stream().filter(i -> "FAILED".equals(i.state())).count();
    return new BulkView(e.getBatchOperationKey(), e.getAction(), e.getLabel(), e.getOperator(), e.getCreatedAt(),
        status.state() == null ? "PENDING" : over || !FINISHED.contains(status.state()) ? status.state() : "ACTIVE",
        items.size(), completed, failed, items);
  }

  private static String count(List<Planned> planned) {
    long orders = planned.stream().map(Planned::orderId).distinct().count();
    return planned.size() + (planned.size() == 1 ? " instance" : " instances")
        + " of " + orders + (orders == 1 ? " order" : " orders");
  }
}
