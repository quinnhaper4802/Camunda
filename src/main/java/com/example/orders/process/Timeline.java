package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * The history of a process instance and the instances it called: every step with when it started,
 * when it ended and how long it took, from Camunda's element instance search (the data Operate's
 * instance history shows). Incidents, resolved or not, are attached to the step they happened at.
 */
@Service
public class Timeline {

  /** Element instances read per process instance; a longer history is cut and flagged. */
  static final int MAX_ELEMENTS = 1000;

  /** Not steps a person would look for: flows, gateways and Camunda's wrappers. */
  static final Set<ElementInstanceType> HIDDEN = Set.of(
      ElementInstanceType.PROCESS,
      ElementInstanceType.SEQUENCE_FLOW,
      ElementInstanceType.EXCLUSIVE_GATEWAY,
      ElementInstanceType.PARALLEL_GATEWAY,
      ElementInstanceType.INCLUSIVE_GATEWAY,
      ElementInstanceType.EVENT_BASED_GATEWAY,
      ElementInstanceType.MULTI_INSTANCE_BODY,
      ElementInstanceType.AD_HOC_SUB_PROCESS_INNER_INSTANCE);

  /** Steps that contain other steps: their duration is not time spent waiting at one place. */
  static final Set<ElementInstanceType> CONTAINERS = Set.of(
      ElementInstanceType.SUB_PROCESS,
      ElementInstanceType.EVENT_SUB_PROCESS,
      ElementInstanceType.AD_HOC_SUB_PROCESS,
      ElementInstanceType.CALL_ACTIVITY);

  private final CamundaClient camunda;

  public Timeline(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public record IncidentView(String errorType, String message, String state, Instant createdAt) {}

  public record Entry(String processId, long processInstanceKey, int depth, String elementId, String name, String type,
      String state, Instant startedAt, Instant endedAt, Long durationMs, IncidentView incident) {}

  public record InstanceView(String processId, long processInstanceKey, Integer version, String state,
      Instant startedAt, Instant endedAt, Long durationMs, boolean truncated) {}

  /** {@code slowest}: the steps that took longest (waits included), containers left out. */
  public record View(boolean available, String message, List<InstanceView> instances, List<Entry> entries,
      List<Entry> slowest) {

    static View unavailable(String message) {
      return new View(false, message, List.of(), List.of(), List.of());
    }
  }

  public View of(Long processInstanceKey) {
    if (processInstanceKey == null) {
      return View.unavailable("The process instance has not been registered yet.");
    }
    Instant now = Instant.now();
    try {
      ProcessInstance root = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join();
      List<InstanceView> instances = new ArrayList<>();
      List<Entry> entries = new ArrayList<>();
      collect(root, 0, now, instances, entries);
      entries.sort(Comparator.comparing(Entry::startedAt, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(Entry::depth));
      List<Entry> slowest = entries.stream()
          .filter(e -> e.durationMs() != null && !CONTAINERS.contains(ElementInstanceType.valueOf(e.type())))
          .sorted(Comparator.comparing(Entry::durationMs).reversed())
          .limit(3)
          .toList();
      return new View(true, null, instances, entries, slowest);
    } catch (ClientException e) {
      if (e instanceof ClientHttpException http && http.code() == 404) {
        return View.unavailable("Camunda doesn't know the process instance yet (its search data lags a moment).");
      }
      return View.unavailable("Camunda could not return the history: " + e.getMessage());
    }
  }

  /** The instance, then (depth first) every instance it called. */
  private void collect(ProcessInstance instance, int depth, Instant now, List<InstanceView> instances, List<Entry> entries) {
    long key = instance.getProcessInstanceKey();
    String processId = instance.getProcessDefinitionId();
    List<ElementInstance> elements = camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(key))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(MAX_ELEMENTS))
        .send().join().items();
    Map<Long, Incident> incidents = new HashMap<>();
    camunda.newIncidentSearchRequest()
        .filter(f -> f.processInstanceKey(key))
        .page(p -> p.limit(100))
        .send().join().items()
        // The newest incident of a step wins (a step can fail, be resolved and fail again)
        .forEach(i -> incidents.merge(i.getElementInstanceKey(), i,
            (a, b) -> instant(b.getCreationTime()) != null && instant(a.getCreationTime()) != null
                && instant(b.getCreationTime()).isAfter(instant(a.getCreationTime())) ? b : a));

    Instant started = instant(instance.getStartDate());
    Instant ended = instant(instance.getEndDate());
    instances.add(new InstanceView(processId, key, instance.getProcessDefinitionVersion(),
        String.valueOf(instance.getState()), started, ended, duration(started, ended, now),
        elements.size() >= MAX_ELEMENTS));

    for (ElementInstance e : elements) {
      if (HIDDEN.contains(e.getType())) {
        continue;
      }
      Instant from = instant(e.getStartDate());
      Instant to = instant(e.getEndDate());
      Incident incident = incidents.get(e.getElementInstanceKey());
      entries.add(new Entry(processId, key, depth, e.getElementId(),
          e.getElementName() == null || e.getElementName().isBlank() ? e.getElementId() : e.getElementName(),
          String.valueOf(e.getType()), String.valueOf(e.getState()), from, to, duration(from, to, now),
          incident == null ? null : new IncidentView(String.valueOf(incident.getErrorType()), incident.getErrorMessage(),
              String.valueOf(incident.getState()), instant(incident.getCreationTime()))));
    }

    for (ProcessInstance child : camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(key))
        .send().join().items()) {
      collect(child, depth + 1, now, instances, entries);
    }
  }

  /** How long it took, or has taken so far if it's still running. */
  static Long duration(Instant from, Instant to, Instant now) {
    if (from == null) {
      return null;
    }
    return Math.max(0, Duration.between(from, to == null ? now : to).toMillis());
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}
