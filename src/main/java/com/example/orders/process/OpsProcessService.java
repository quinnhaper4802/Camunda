package com.example.orders.process;

import com.example.orders.ops.OpsConflictException;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.MigrateProcessInstanceCommandStep1.MigrateProcessInstanceCommandFinalStep;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.ProcessInstance;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Operator tools on running process instances: where an order is stuck, process instance
 * modification (skip a step, re-run a step), incident retry, and process instance migration
 * to the newest version of a process.
 */
@Service
public class OpsProcessService {

  /** The processes this app deploys (shown in the Ops view). */
  public static final List<String> PROCESSES = List.of("order-process", "shipping-process", "restock-process",
      "return-process", "recall-process", "subscription-process", "stock-report", "support-case", "support-case-ai",
      "waitlist-process", "feedback-process", "scheduled-order",
      "webhook-delivery", "stock-count", "ops-digest");

  static final String ORDER_PROCESS = "order-process";
  static final String SHIPPING_PROCESS = "shipping-process";
  static final String SHIP_TASK = "Task_ShipOrder";
  static final String AWAIT_DELIVERY = "ReceiveTask_AwaitDelivery";
  static final String APPROVAL_TASK = "UserTask_ApproveOrder";
  static final String AI_REVIEW = "Task_AiRiskReview";

  private final CamundaClient camunda;
  /** Flow nodes per process definition key: a deployed version never changes, so this can be cached. */
  private final Map<Long, Map<String, String>> nodesByDefinition = new ConcurrentHashMap<>();
  /**
   * Instances this app just migrated, with the definition they moved to. The search API lags a
   * moment behind the engine, so right after a migration it still reports the old version.
   */
  private final Map<Long, ProcessDefinition> movedTo = new ConcurrentHashMap<>();

  public OpsProcessService(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public record VersionInfo(int version, long processDefinitionKey, long running) {}

  public record ProcessInfo(String processId, int latestVersion, long latestKey, long running,
      List<VersionInfo> versions) {}

  /** Where an order's process instance is, as far as the repair tools care. */
  public record Situation(long processInstanceKey, int version, int latestVersion, String state,
      Long shippingInstanceKey, Long shipTaskElementKey, Long incidentKey, Long jobKey, String incidentMessage,
      Long approvalElementKey) {

    public boolean active() {
      return "ACTIVE".equals(state);
    }
  }

  /** Every deployed version of each process, with how many instances of it are still running. */
  public List<ProcessInfo> processes() {
    List<ProcessInfo> result = new ArrayList<>();
    for (String processId : PROCESSES) {
      List<ProcessDefinition> definitions = definitions(processId);
      if (definitions.isEmpty()) {
        continue;
      }
      ProcessDefinition latest = definitions.get(definitions.size() - 1);
      List<VersionInfo> versions = new ArrayList<>();
      long running = 0;
      for (ProcessDefinition d : definitions) {
        long count = runningCount(d.getProcessDefinitionKey());
        running += count;
        if (count > 0 || d == latest) {
          versions.add(new VersionInfo(d.getVersion(), d.getProcessDefinitionKey(), count));
        }
      }
      result.add(new ProcessInfo(processId, latest.getVersion(), latest.getProcessDefinitionKey(), running,
          versions.reversed()));
    }
    return result;
  }

  /** The result of moving one instance: the new version, or why Camunda refused. */
  public record Moved(long processInstanceKey, int fromVersion, int toVersion, String refusal) {
    public boolean ok() {
      return refusal == null;
    }
  }

  /**
   * Migrates up to limit running instances of one version of a process to its newest version,
   * one instance at a time (each one either moves completely or not at all).
   *
   * @throws OpsConflictException if that version is the newest or doesn't exist
   */
  public List<Moved> migrateVersion(String processId, int fromVersion, int limit) {
    List<ProcessDefinition> definitions = definitions(processId);
    ProcessDefinition source = definitions.stream().filter(d -> d.getVersion() == fromVersion).findFirst()
        .orElseThrow(() -> new OpsConflictException(processId + " has no version " + fromVersion + "."));
    ProcessDefinition target = definitions.get(definitions.size() - 1);
    if (fromVersion >= target.getVersion()) {
      throw new OpsConflictException(processId + " version " + fromVersion + " is already the newest.");
    }
    List<Moved> result = new ArrayList<>();
    for (ProcessInstance instance : camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionKey(source.getProcessDefinitionKey()).state(ProcessInstanceState.ACTIVE))
        .page(p -> p.limit(limit))
        .send().join().items()) {
      result.add(migrate(instance.getProcessInstanceKey(), source, target));
    }
    return result;
  }

  /** How many instances of this version are still running. */
  public long running(String processId, int version) {
    return definitions(processId).stream().filter(d -> d.getVersion() == version).findFirst()
        .map(d -> runningCount(d.getProcessDefinitionKey())).orElse(0L);
  }

  /** Migrates one instance to the newest version of its process. */
  public Moved migrateToLatest(long processInstanceKey) {
    ProcessInstance instance = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join();
    List<ProcessDefinition> definitions = definitions(instance.getProcessDefinitionId());
    ProcessDefinition target = definitions.get(definitions.size() - 1);
    long currentKey = currentDefinitionKey(processInstanceKey, instance.getProcessDefinitionKey(), definitions);
    ProcessDefinition source = definitions.stream()
        .filter(d -> d.getProcessDefinitionKey() == currentKey).findFirst()
        .orElseThrow(() -> new OpsConflictException("The instance's process version is not deployed any more."));
    if (source.getVersion() >= target.getVersion()) {
      throw new OpsConflictException("The order already runs on the newest version (" + target.getVersion() + ").");
    }
    return migrate(processInstanceKey, source, target);
  }

  private Moved migrate(long processInstanceKey, ProcessDefinition source, ProcessDefinition target) {
    Map<String, String> from = nodes(source.getProcessDefinitionKey());
    Map<String, String> to = nodes(target.getProcessDefinitionKey());
    MigrateProcessInstanceCommandFinalStep command = null;
    for (String id : MigrationPlanner.sameElements(from, to)) {
      command = (command == null
          ? camunda.newMigrateProcessInstanceCommand(processInstanceKey).migrationPlan(target.getProcessDefinitionKey())
          : command).addMappingInstruction(id, id);
    }
    if (command == null) {
      return new Moved(processInstanceKey, source.getVersion(), target.getVersion(),
          "The two versions have no element in common.");
    }
    try {
      command.send().join();
      movedTo.put(processInstanceKey, target);
      return new Moved(processInstanceKey, source.getVersion(), target.getVersion(), null);
    } catch (ClientException e) {
      return new Moved(processInstanceKey, source.getVersion(), target.getVersion(),
          MigrationPlanner.reason(e.getMessage()));
    }
  }

  /** Where an order's instance is: its version, its shipping child, an incident, an open approval. */
  public Situation situation(long processInstanceKey) {
    ProcessInstance root = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join();
    List<ProcessDefinition> definitions = definitions(root.getProcessDefinitionId());
    int latest = definitions.isEmpty() ? root.getProcessDefinitionVersion()
        : definitions.get(definitions.size() - 1).getVersion();

    Long shippingKey = null;
    Long shipTask = null;
    Long incidentKey = null;
    Long jobKey = null;
    String incidentMessage = null;
    Optional<ProcessInstance> shipping = camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(processInstanceKey).processDefinitionId(SHIPPING_PROCESS)
            .state(ProcessInstanceState.ACTIVE))
        .send().join().items().stream().findFirst();
    if (shipping.isPresent()) {
      shippingKey = shipping.get().getProcessInstanceKey();
      long child = shippingKey;
      shipTask = activeElements(child, SHIP_TASK).stream().findFirst()
          .map(ElementInstance::getElementInstanceKey).orElse(null);
      Optional<Incident> incident = camunda.newIncidentSearchRequest()
          .filter(f -> f.processInstanceKey(child).elementId(SHIP_TASK).state(IncidentState.ACTIVE))
          .send().join().items().stream().findFirst();
      if (incident.isPresent()) {
        incidentKey = incident.get().getIncidentKey();
        jobKey = incident.get().getJobKey();
        incidentMessage = incident.get().getErrorMessage();
      }
    }
    // The approval is a multi-instance (one round per approver): terminate its body, not one round
    List<ElementInstance> approval = activeElements(processInstanceKey, APPROVAL_TASK);
    Long approvalKey = approval.stream()
        .sorted(Comparator.comparing(e -> e.getType() == ElementInstanceType.MULTI_INSTANCE_BODY ? 0 : 1))
        .map(ElementInstance::getElementInstanceKey).findFirst().orElse(null);

    long currentKey = currentDefinitionKey(processInstanceKey, root.getProcessDefinitionKey(), definitions);
    int version = definitions.stream().filter(d -> d.getProcessDefinitionKey() == currentKey)
        .map(ProcessDefinition::getVersion).findFirst().orElse(root.getProcessDefinitionVersion());
    return new Situation(processInstanceKey, version, latest,
        String.valueOf(root.getState()), shippingKey, shipTask, incidentKey, jobKey, incidentMessage, approvalKey);
  }

  /**
   * Retries the failed "Ship order" job: turns the simulated outage off, gives the job its
   * retries back and resolves the incident, so the worker gets the job again.
   */
  public void retryShipping(Situation s) {
    requireIncident(s);
    camunda.newSetVariablesCommand(s.shippingInstanceKey()).variables(Map.of("simulateShippingOutage", false))
        .send().join();
    camunda.newUpdateRetriesCommand(s.jobKey()).retries(3).send().join();
    camunda.newResolveIncidentCommand(s.incidentKey()).send().join();
  }

  /**
   * Skips "Ship order" (process instance modification): terminates the task, which also clears
   * its incident, and activates "Wait for delivery confirmation" with the tracking number the
   * warehouse gave by hand.
   */
  public void skipShipping(Situation s, String trackingNumber) {
    if (s.shipTaskElementKey() == null) {
      throw new OpsConflictException("The order is not at \"Ship order\".");
    }
    camunda.newSetVariablesCommand(s.shippingInstanceKey())
        .variables(Map.of("trackingNumber", trackingNumber, "simulateShippingOutage", false))
        .send().join();
    camunda.newModifyProcessInstanceCommand(s.shippingInstanceKey())
        .terminateElement(s.shipTaskElementKey())
        .and()
        .activateElement(AWAIT_DELIVERY)
        .send().join();
  }

  /**
   * Re-runs the AI risk review (process instance modification): terminates the open approval
   * and activates "AI risk review", whose result then opens the approval again.
   */
  public void rerunAiReview(Situation s) {
    if (s.approvalElementKey() == null) {
      throw new OpsConflictException("The order is not waiting for approval.");
    }
    camunda.newModifyProcessInstanceCommand(s.processInstanceKey())
        .terminateElement(s.approvalElementKey())
        .and()
        .activateElement(AI_REVIEW)
        .send().join();
  }

  private static void requireIncident(Situation s) {
    if (s.incidentKey() == null || s.jobKey() == null) {
      throw new OpsConflictException("\"Ship order\" has no incident to retry.");
    }
  }

  private List<ElementInstance> activeElements(long processInstanceKey, String elementId) {
    return camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).elementId(elementId).state(ElementInstanceState.ACTIVE))
        .send().join().items();
  }

  /**
   * The definition an instance runs on: what the search API says, unless this app migrated it
   * a moment ago and the search data hasn't caught up yet.
   */
  private long currentDefinitionKey(long processInstanceKey, long searchKey, List<ProcessDefinition> definitions) {
    ProcessDefinition moved = movedTo.get(processInstanceKey);
    if (moved == null) {
      return searchKey;
    }
    int searchVersion = definitions.stream().filter(d -> d.getProcessDefinitionKey() == searchKey)
        .map(ProcessDefinition::getVersion).findFirst().orElse(0);
    if (searchVersion >= moved.getVersion()) {
      movedTo.remove(processInstanceKey); // caught up
      return searchKey;
    }
    return moved.getProcessDefinitionKey();
  }

  /** All versions of a process, oldest first (for bulk migrations). */
  public List<ProcessDefinition> versionsOf(String processId) {
    return definitions(processId);
  }

  /** The element ids two versions share: the mapping instructions of a migration between them. */
  public List<String> commonElements(long sourceDefinitionKey, long targetDefinitionKey) {
    return List.copyOf(MigrationPlanner.sameElements(nodes(sourceDefinitionKey), nodes(targetDefinitionKey)));
  }

  /** All versions of a process, oldest first. */
  private List<ProcessDefinition> definitions(String processId) {
    return camunda.newProcessDefinitionSearchRequest()
        .filter(f -> f.processDefinitionId(processId))
        .page(p -> p.limit(500))
        .send().join().items().stream()
        .sorted(Comparator.comparingInt(ProcessDefinition::getVersion))
        .toList();
  }

  private long runningCount(long processDefinitionKey) {
    Long total = camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionKey(processDefinitionKey).state(ProcessInstanceState.ACTIVE))
        .page(p -> p.limit(1))
        .send().join().page().totalItems();
    return total == null ? 0 : total;
  }

  private Map<String, String> nodes(long processDefinitionKey) {
    return nodesByDefinition.computeIfAbsent(processDefinitionKey, key ->
        MigrationPlanner.flowNodes(camunda.newProcessDefinitionGetXmlRequest(key).send().join()));
  }
}
