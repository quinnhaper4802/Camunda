package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.ProcessInstanceSequenceFlow;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * The path one process instance took through its diagram: which elements it went through (how often,
 * whether they completed, are active or were terminated), where an incident is open and which sequence
 * flows it took ({@code newProcessInstanceSequenceFlowsRequest}). The dashboard draws it on the BPMN of
 * the exact version the instance runs on.
 */
@Service
public class InstancePath {

  static final int MAX_ELEMENTS = 1000;

  private final CamundaClient camunda;

  public InstancePath(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public record Step(String elementId, String name, String type, int completed, int active, int terminated,
      String incident) {}

  /** An instance of the family (the root and what it called), to pick which one to draw. */
  public record Related(String processId, long processInstanceKey, Integer version, String state, int depth) {}

  public record PathView(boolean available, String message, String processId, long processInstanceKey,
      long processDefinitionKey, Integer version, String state, List<Step> steps, List<String> flows,
      List<Related> instances, boolean truncated) {

    static PathView unavailable(String message) {
      return new PathView(false, message, null, 0, 0, null, null, List.of(), List.of(), List.of(), false);
    }
  }

  /** {@code instanceKey}: which instance of the family to draw; null for the root. */
  public PathView of(Long rootKey, Long instanceKey) {
    if (rootKey == null) {
      return PathView.unavailable("The process instance has not been registered yet.");
    }
    List<ProcessInstance> family = new ArrayList<>();
    List<Integer> depths = new ArrayList<>();
    try {
      collect(camunda.newProcessInstanceGetRequest(rootKey).send().join(), 0, family, depths);
    } catch (ClientHttpException e) {
      if (e.code() == 404) {
        return PathView.unavailable("Camunda doesn't know the process instance yet (its search data lags a moment).");
      }
      throw e;
    }
    ProcessInstance instance = family.stream()
        .filter(i -> instanceKey != null && instanceKey.equals(i.getProcessInstanceKey()))
        .findFirst().orElse(family.get(0));
    if (instanceKey != null && !instanceKey.equals(instance.getProcessInstanceKey())) {
      return PathView.unavailable("Instance " + instanceKey + " doesn't belong to this order.");
    }
    long key = instance.getProcessInstanceKey();

    List<ElementInstance> elements = camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(key))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(MAX_ELEMENTS))
        .send().join().items();
    Map<String, String> incidents = new HashMap<>();
    camunda.newIncidentSearchRequest()
        .filter(f -> f.processInstanceKey(key).state(IncidentState.ACTIVE))
        .page(p -> p.limit(100))
        .send().join().items()
        .forEach(i -> incidents.putIfAbsent(i.getElementId(), i.getErrorMessage() == null ? String.valueOf(i.getErrorType()) : i.getErrorMessage()));

    Map<String, int[]> counts = new LinkedHashMap<>();
    Map<String, ElementInstance> first = new HashMap<>();
    for (ElementInstance e : elements) {
      if (e.getType() == ElementInstanceType.PROCESS) {
        continue;
      }
      int[] c = counts.computeIfAbsent(e.getElementId(), id -> new int[3]);
      first.putIfAbsent(e.getElementId(), e);
      if (e.getType() == ElementInstanceType.MULTI_INSTANCE_BODY) {
        continue; // its iterations carry the same element id and are counted instead
      }
      if (e.getState() == ElementInstanceState.ACTIVE) {
        c[1]++;
      } else if (e.getState() == ElementInstanceState.TERMINATED) {
        c[2]++;
      } else {
        c[0]++;
      }
    }
    List<Step> steps = new ArrayList<>();
    counts.forEach((id, c) -> {
      ElementInstance e = first.get(id);
      String name = e.getElementName() == null || e.getElementName().isBlank() ? id : e.getElementName();
      steps.add(new Step(id, name, String.valueOf(e.getType()), c[0], c[1], c[2], incidents.get(id)));
    });
    Set<String> flows = new LinkedHashSet<>();
    for (ProcessInstanceSequenceFlow flow : camunda.newProcessInstanceSequenceFlowsRequest(key).send().join()) {
      flows.add(flow.getElementId());
    }
    List<Related> related = new ArrayList<>();
    for (int i = 0; i < family.size(); i++) {
      ProcessInstance p = family.get(i);
      related.add(new Related(p.getProcessDefinitionId(), p.getProcessInstanceKey(), p.getProcessDefinitionVersion(),
          String.valueOf(p.getState()), depths.get(i)));
    }
    return new PathView(true, null, instance.getProcessDefinitionId(), key, instance.getProcessDefinitionKey(),
        instance.getProcessDefinitionVersion(), String.valueOf(instance.getState()), steps, List.copyOf(flows),
        related, elements.size() >= MAX_ELEMENTS);
  }

  private void collect(ProcessInstance instance, int depth, List<ProcessInstance> family, List<Integer> depths) {
    family.add(instance);
    depths.add(depth);
    if (family.size() > 20) {
      return;
    }
    for (ProcessInstance child : camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(instance.getProcessInstanceKey()))
        .send().join().items()) {
      collect(child, depth + 1, family, depths);
    }
  }
}
