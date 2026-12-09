package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.command.CreateBatchOperationCommandStep1.ProcessInstanceMigrationStep;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.filter.ProcessInstanceFilter;
import io.camunda.client.api.search.response.BatchOperation;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Camunda batch operations on instances the operator picked: resolve incidents, migrate to the
 * newest version. Every batch is filtered by the exact list of instance keys, never by a broad
 * query, so it can't reach instances nobody selected.
 */
@Service
public class BatchOperations {

  public static final int MAX_INSTANCES = 100;

  private final CamundaClient camunda;
  private final OpsProcessService ops;

  public BatchOperations(CamundaClient camunda, OpsProcessService ops) {
    this.camunda = camunda;
    this.ops = ops;
  }

  /** A running instance of an order: the order-process root or one of its children. */
  public record Instance(long key, String processId, long definitionKey, int version, boolean incident) {}

  public record Item(long processInstanceKey, String state, String error, Instant processedAt) {}

  /** {@code processed}: how many items Camunda counts as completed or failed (the items search may lag behind). */
  public record Status(String state, String type, Instant startedAt, Instant endedAt, int processed, List<Item> items) {}

  /**
   * The order's root instance and its running children; empty if the root isn't running any more.
   * {@code incident} means the instance itself has one: Camunda also flags the parents of an
   * instance with an incident, which a resolve batch would find nothing to do for.
   */
  public List<Instance> family(long rootKey) {
    ProcessInstance root = camunda.newProcessInstanceGetRequest(rootKey).send().join();
    if (root.getState() != ProcessInstanceState.ACTIVE) {
      return List.of();
    }
    List<Instance> family = new ArrayList<>();
    family.add(instance(root));
    camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(rootKey).state(ProcessInstanceState.ACTIVE))
        .send().join().items().forEach(child -> family.add(instance(child)));
    return family.stream()
        .map(i -> i.incident() && !ownsIncident(i.key())
            ? new Instance(i.key(), i.processId(), i.definitionKey(), i.version(), false) : i)
        .toList();
  }

  private boolean ownsIncident(long processInstanceKey) {
    return !camunda.newIncidentSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).state(IncidentState.ACTIVE))
        .page(p -> p.limit(1))
        .send().join().items().isEmpty();
  }

  /** Newest version of a process: {definitionKey, version}, or null if none is deployed. */
  public ProcessDefinition latest(String processId) {
    List<ProcessDefinition> versions = ops.versionsOf(processId);
    return versions.isEmpty() ? null : versions.get(versions.size() - 1);
  }

  public List<String> mapping(long sourceDefinitionKey, long targetDefinitionKey) {
    return ops.commonElements(sourceDefinitionKey, targetDefinitionKey);
  }

  /**
   * Turns the simulated shipping outage off, so a retried "Ship order" can succeed (the same
   * fix as the single-order repair).
   */
  public void clearSimulatedOutage(long shippingInstanceKey) {
    camunda.newSetVariablesCommand(shippingInstanceKey).variables(Map.of("simulateShippingOutage", false))
        .send().join();
  }

  /** One batch that resolves the incidents of these instances; Camunda gives failed jobs their retries back. */
  public String resolveIncidents(List<Long> instanceKeys) {
    requireSome(instanceKeys);
    List<Long> keys = List.copyOf(instanceKeys);
    return camunda.newCreateBatchOperationCommand()
        .resolveIncident()
        .filter(f -> f.processInstanceKey(k -> k.in(keys)))
        .send().join().getBatchOperationKey();
  }

  /** One batch that migrates these instances (all on the same version) to the target version. */
  public String migrate(List<Long> instanceKeys, long targetDefinitionKey, List<String> sameElements) {
    requireSome(instanceKeys);
    if (sameElements.isEmpty()) {
      throw new IllegalArgumentException("No element in common: nothing to map.");
    }
    ProcessInstanceMigrationStep<ProcessInstanceFilter> step = camunda.newCreateBatchOperationCommand()
        .migrateProcessInstance()
        .targetProcessDefinitionKey(targetDefinitionKey);
    for (String id : sameElements) {
      step = step.addMappingInstruction(id, id);
    }
    List<Long> keys = List.copyOf(instanceKeys);
    return step.filter(f -> f.processInstanceKey(k -> k.in(keys))).send().join().getBatchOperationKey();
  }

  /** The batch and what happened to each instance. Null state while Camunda's search hasn't seen it yet. */
  public Status status(String batchOperationKey) {
    BatchOperation batch;
    try {
      batch = camunda.newBatchOperationGetRequest(batchOperationKey).send().join();
    } catch (ClientException e) {
      if (e instanceof ClientHttpException http && http.code() == 404) {
        return new Status(null, null, null, null, 0, List.of());
      }
      throw e;
    }
    List<Item> items = camunda.newBatchOperationItemsSearchRequest()
        .filter(f -> f.batchOperationKey(batchOperationKey))
        .page(p -> p.limit(MAX_INSTANCES))
        .send().join().items().stream()
        .map(i -> new Item(i.getProcessInstanceKey() == null ? i.getItemKey() : i.getProcessInstanceKey(),
            String.valueOf(i.getStatus()), i.getErrorMessage(), instant(i.getProcessedDate())))
        .toList();
    int processed = (batch.getOperationsCompletedCount() == null ? 0 : batch.getOperationsCompletedCount())
        + (batch.getOperationsFailedCount() == null ? 0 : batch.getOperationsFailedCount());
    return new Status(String.valueOf(batch.getStatus()), String.valueOf(batch.getType()),
        instant(batch.getStartDate()), instant(batch.getEndDate()), processed, items);
  }

  /**
   * Running order instances worth a bulk action, newest first: with an incident (in the order or
   * its shipping child), or on an older version than the newest. Returns order-process root keys.
   */
  public List<Long> candidates(boolean withIncident, int limit) {
    List<Long> roots = new ArrayList<>();
    for (String processId : List.of(OpsProcessService.PROCESSES.get(0), OpsProcessService.SHIPPING_PROCESS)) {
      ProcessDefinition newest = latest(processId);
      if (newest == null) {
        continue;
      }
      List<ProcessInstance> found = camunda.newProcessInstanceSearchRequest()
          .filter(f -> {
            f.processDefinitionId(processId).state(ProcessInstanceState.ACTIVE);
            if (withIncident) {
              f.hasIncident(true);
            } else {
              f.processDefinitionVersion(v -> v.lt(newest.getVersion()));
            }
          })
          .sort(s -> s.startDate().desc())
          .page(p -> p.limit(limit))
          .send().join().items();
      for (ProcessInstance p : found) {
        Long root = OpsProcessService.SHIPPING_PROCESS.equals(processId) ? p.getParentProcessInstanceKey()
            : (Long) p.getProcessInstanceKey();
        if (root != null && !roots.contains(root)) {
          roots.add(root);
        }
      }
    }
    return roots.size() > limit ? roots.subList(0, limit) : roots;
  }

  private static void requireSome(List<Long> keys) {
    if (keys == null || keys.isEmpty() || keys.size() > MAX_INSTANCES) {
      throw new IllegalArgumentException("A batch needs 1 to " + MAX_INSTANCES + " instances.");
    }
  }

  private static Instance instance(ProcessInstance p) {
    return new Instance(p.getProcessInstanceKey(), p.getProcessDefinitionId(), p.getProcessDefinitionKey(),
        p.getProcessDefinitionVersion(), Boolean.TRUE.equals(p.getHasIncident()));
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}
