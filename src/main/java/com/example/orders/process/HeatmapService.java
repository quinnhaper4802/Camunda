package com.example.orders.process;

import com.example.orders.ops.OpsConflictException;
import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.statistics.response.ProcessElementStatistics;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Where a process's instances are: per step, how many are there now, how many have an incident,
 * how many went through, and since when the oldest one waits. Built on Camunda's process
 * definition statistics (one request per version) and the element instance search.
 */
@Service
public class HeatmapService {

  /** Which instances to count. */
  public enum Window {
    /** Instances still running: where they are now. */
    RUNNING,
    /** Instances started in the last 24 hours, running or not: where they went. */
    DAY,
    /** Every instance ever. */
    ALL
  }

  private static final Duration DAY = Duration.ofHours(24);

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final Map<Long, String> xmlByDefinition = new ConcurrentHashMap<>();

  public HeatmapService(CamundaClient camunda, OrderRepository orders) {
    this.camunda = camunda;
    this.orders = orders;
  }

  /**
   * One step of the process, with its numbers. Camunda counts an element that has an incident
   * under incidents, not active: here = active + incidents is how many instances are at the step.
   */
  public record Step(String elementId, String name, String type, long here, long incidents, long completed,
      long canceled, Instant oldestSince, boolean onLatest) {}

  public record Heatmap(String processId, Window window, int latestVersion, List<Integer> versions,
      long instances, long withIncident, List<Step> steps) {}

  /** An instance waiting at a step. */
  public record Waiting(long processInstanceKey, String orderId, Instant since, boolean hasIncident) {}

  public Heatmap heatmap(String processId, Window window) {
    List<ProcessDefinition> definitions = definitions(processId);
    ProcessDefinition latest = definitions.get(definitions.size() - 1);
    OffsetDateTime since = OffsetDateTime.now(ZoneOffset.UTC).minus(DAY);

    Map<String, long[]> counts = new LinkedHashMap<>(); // elementId -> active, incidents, completed, canceled
    List<Integer> counted = new ArrayList<>();
    for (ProcessDefinition d : definitions) {
      List<ProcessElementStatistics> stats = camunda
          .newProcessDefinitionElementStatisticsRequest(d.getProcessDefinitionKey())
          .filter(f -> {
            if (window == Window.RUNNING) {
              f.state(ProcessInstanceState.ACTIVE);
            } else if (window == Window.DAY) {
              f.startDate(p -> p.gte(since));
            }
          })
          .send().join();
      if (stats.isEmpty()) {
        continue;
      }
      counted.add(d.getVersion());
      for (ProcessElementStatistics s : stats) {
        long[] c = counts.computeIfAbsent(s.getElementId(), k -> new long[4]);
        c[0] += n(s.getActive());
        c[1] += n(s.getIncidents());
        c[2] += n(s.getCompleted());
        c[3] += n(s.getCanceled());
      }
    }

    Map<String, String[]> nodes = nodes(latest.getProcessDefinitionKey()); // id -> type, name
    Set<String> ids = new LinkedHashSet<>(nodes.keySet());
    ids.addAll(counts.keySet()); // steps only older versions still have
    List<Step> steps = new ArrayList<>();
    for (String id : ids) {
      long[] c = counts.getOrDefault(id, new long[4]);
      String[] node = nodes.get(id);
      long here = c[0] + c[1];
      Instant oldest = here > 0 ? oldestActive(processId, id) : null;
      steps.add(new Step(id, node == null ? null : node[1], node == null ? null : node[0], here, c[1], c[2], c[3],
          oldest, node != null));
    }
    return new Heatmap(processId, window, latest.getVersion(), counted.reversed(),
        instances(processId, window, since, false), instances(processId, window, since, true),
        steps);
  }

  /** The instances waiting at a step, the longest-waiting first, with their order where there is one. */
  public List<Waiting> waiting(String processId, String elementId, int limit) {
    definitions(processId); // unknown process -> 409
    Map<Long, Waiting> byInstance = new LinkedHashMap<>();
    for (ElementInstance e : camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).elementId(elementId).state(ElementInstanceState.ACTIVE))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(limit * 2)) // a multi-instance step has its body and an inner instance
        .send().join().items()) {
      if (byInstance.size() >= limit) {
        break;
      }
      byInstance.computeIfAbsent(e.getProcessInstanceKey(), key -> new Waiting(key, orderOf(processId, key),
          instant(e.getStartDate()), Boolean.TRUE.equals(e.getIncident())));
    }
    return new ArrayList<>(byInstance.values());
  }

  /** The BPMN of the newest version (the dashboard draws it from its diagram interchange). */
  public String diagram(String processId) {
    List<ProcessDefinition> definitions = definitions(processId);
    return xml(definitions.get(definitions.size() - 1).getProcessDefinitionKey());
  }

  /** How many instances the window covers (steps can't be summed: a sub-process and its task both count). */
  private long instances(String processId, Window window, OffsetDateTime since, boolean onlyWithIncident) {
    Long total = camunda.newProcessInstanceSearchRequest()
        .filter(f -> {
          f.processDefinitionId(processId);
          if (onlyWithIncident) {
            f.hasIncident(true);
          }
          if (window == Window.RUNNING) {
            f.state(ProcessInstanceState.ACTIVE);
          } else if (window == Window.DAY) {
            f.startDate(p -> p.gte(since));
          }
        })
        .page(p -> p.limit(1))
        .send().join().page().totalItems();
    return total == null ? 0 : total;
  }

  private Instant oldestActive(String processId, String elementId) {
    return camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).elementId(elementId).state(ElementInstanceState.ACTIVE))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(1))
        .send().join().items().stream().findFirst()
        .map(e -> instant(e.getStartDate())).orElse(null);
  }

  /** The order an instance belongs to: its own for order-process, its parent's for the shipping child. */
  private String orderOf(String processId, long processInstanceKey) {
    Long orderInstance = switch (processId) {
      case "order-process" -> processInstanceKey;
      case "shipping-process" -> {
        ProcessInstance child = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join();
        yield child.getParentProcessInstanceKey();
      }
      default -> null;
    };
    return orderInstance == null ? null : orders.findOrderIdByProcessInstanceKey(orderInstance).orElse(null);
  }

  private List<ProcessDefinition> definitions(String processId) {
    if (!OpsProcessService.PROCESSES.contains(processId)) {
      throw new OpsConflictException("Unknown process " + processId + ".");
    }
    List<ProcessDefinition> definitions = camunda.newProcessDefinitionSearchRequest()
        .filter(f -> f.processDefinitionId(processId))
        .page(p -> p.limit(500))
        .send().join().items().stream()
        .sorted(Comparator.comparingInt(ProcessDefinition::getVersion))
        .toList();
    if (definitions.isEmpty()) {
      throw new OpsConflictException(processId + " is not deployed yet.");
    }
    return definitions;
  }

  private Map<String, String[]> nodes(long processDefinitionKey) {
    Map<String, String> types = MigrationPlanner.flowNodes(xml(processDefinitionKey));
    Map<String, String> names = MigrationPlanner.names(xml(processDefinitionKey));
    Map<String, String[]> nodes = new HashMap<>();
    types.forEach((id, type) -> nodes.put(id, new String[] {type, names.get(id)}));
    // keep document order
    Map<String, String[]> ordered = new LinkedHashMap<>();
    types.keySet().forEach(id -> ordered.put(id, nodes.get(id)));
    return ordered;
  }

  /** The BPMN of one deployed version (immutable, so it is kept). */
  public String xml(long processDefinitionKey) {
    return xmlByDefinition.computeIfAbsent(processDefinitionKey,
        key -> camunda.newProcessDefinitionGetXmlRequest(key).send().join());
  }

  private static long n(Long value) {
    return value == null ? 0 : value;
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
