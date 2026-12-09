package com.example.orders.process;

import com.example.orders.ops.RepairEntity;
import com.example.orders.ops.RepairRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.Variable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The variables of a process instance and the instances it called, grouped by the scope they live in
 * (the process instance, or a sub-process, task or multi-instance iteration with local variables), from
 * Camunda's variable search. An operator can change a variable of a scope that is still active
 * ({@code newSetVariablesCommand} with {@code local = true}), as in Operate; ids the app and the message
 * subscriptions rely on stay read-only.
 */
@Service
public class VariableInspector {

  private static final Logger LOG = LoggerFactory.getLogger(VariableInspector.class);
  static final int MAX_VARIABLES = 500;
  public static final int MAX_VALUE = 10_000;
  static final Duration REMEMBER = Duration.ofSeconds(30);

  /** Variables the app and the message subscriptions rely on: changing them would cut the instance off. */
  static final Map<String, String> READ_ONLY = Map.of(
      "orderId", "identifies the order: the app's database and the message subscriptions (=orderId) rely on it",
      "returnId", "identifies the return: the app's database and the message subscriptions rely on it",
      "caseId", "identifies the support case in the app's database",
      "subscriptionId", "identifies the subscription: the app's database and the message subscriptions rely on it",
      "loopCounter", "Camunda sets it for each multi-instance iteration");

  private final CamundaClient camunda;
  private final RepairRepository log;
  private final ObjectMapper json = new ObjectMapper();
  /** Values just set, by scope and name: the search lags a moment behind the engine. */
  private final Map<String, Edited> recent = new ConcurrentHashMap<>();

  public VariableInspector(CamundaClient camunda, RepairRepository log) {
    this.camunda = camunda;
    this.log = log;
  }

  record Edited(String value, Instant at) {}

  public record VariableView(long variableKey, String name, String value, boolean truncated, boolean editable,
      String readOnlyReason) {}

  /** {@code elementId} is null for the process instance itself. */
  public record ScopeView(long scopeKey, String processId, long processInstanceKey, String elementId, String name,
      String type, boolean active, List<VariableView> variables) {}

  public record View(boolean available, String message, List<ScopeView> scopes, int variables) {

    static View unavailable(String message) {
      return new View(false, message, List.of(), 0);
    }
  }

  public View of(Long processInstanceKey) {
    if (processInstanceKey == null) {
      return View.unavailable("The process instance has not been registered yet.");
    }
    List<ProcessInstance> instances = new ArrayList<>();
    try {
      collect(camunda.newProcessInstanceGetRequest(processInstanceKey).send().join(), instances);
    } catch (ClientHttpException e) {
      if (e.code() == 404) {
        return View.unavailable("Camunda doesn't know the process instance yet (its search data lags a moment).");
      }
      throw e;
    }
    Instant now = Instant.now();
    recent.values().removeIf(e -> e.at().plus(REMEMBER).isBefore(now));
    List<ScopeView> scopes = new ArrayList<>();
    int count = 0;
    for (ProcessInstance instance : instances) {
      long key = instance.getProcessInstanceKey();
      String processId = instance.getProcessDefinitionId();
      boolean running = instance.getState() == ProcessInstanceState.ACTIVE;
      List<Variable> variables = camunda.newVariableSearchRequest()
          .filter(f -> f.processInstanceKey(key))
          .page(p -> p.limit(MAX_VARIABLES))
          .send().join().items();
      Map<Long, ElementInstance> elements = new HashMap<>();
      if (variables.stream().anyMatch(v -> v.getScopeKey() != null && v.getScopeKey() != key)) {
        camunda.newElementInstanceSearchRequest()
            .filter(f -> f.processInstanceKey(key))
            .page(p -> p.limit(1000))
            .send().join().items()
            .forEach(e -> elements.put(e.getElementInstanceKey(), e));
      }
      Map<Long, List<VariableView>> byScope = new LinkedHashMap<>();
      byScope.put(key, new ArrayList<>());
      variables.stream().sorted(Comparator.comparing(Variable::getScopeKey).thenComparing(Variable::getName))
          .forEach(v -> {
            long scope = v.getScopeKey() == null ? key : v.getScopeKey();
            ElementInstance element = elements.get(scope);
            boolean active = scope == key ? running
                : running && element != null && element.getState() == ElementInstanceState.ACTIVE;
            Edited edited = recent.get(scope + "|" + v.getName());
            String reason = READ_ONLY.get(v.getName());
            byScope.computeIfAbsent(scope, s -> new ArrayList<>()).add(new VariableView(v.getVariableKey(), v.getName(),
                edited == null ? v.getValue() : edited.value(),
                edited == null && Boolean.TRUE.equals(v.isTruncated()),
                active && reason == null,
                reason != null ? reason : active ? null : scope == key ? "the instance has ended" : "this step has ended"));
          });
      for (Map.Entry<Long, List<VariableView>> e : byScope.entrySet()) {
        long scope = e.getKey();
        if (e.getValue().isEmpty() && scope != key) {
          continue;
        }
        ElementInstance element = elements.get(scope);
        boolean active = scope == key ? running
            : running && element != null && element.getState() == ElementInstanceState.ACTIVE;
        scopes.add(new ScopeView(scope, processId, key,
            scope == key ? null : element == null ? null : element.getElementId(),
            scope == key ? processId : element == null ? "scope " + scope
                : element.getElementName() == null || element.getElementName().isBlank() ? element.getElementId()
                : element.getElementName(),
            scope == key ? "PROCESS" : element == null ? null : String.valueOf(element.getType()),
            active, List.copyOf(e.getValue())));
        count += e.getValue().size();
      }
    }
    return new View(true, null, scopes, count);
  }

  /** The whole value of a variable the search cut short. */
  public String fullValue(Long processInstanceKey, long variableKey) {
    Variable v = camunda.newVariableGetRequest(variableKey).send().join();
    if (!belongs(processInstanceKey, v.getProcessInstanceKey())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such variable in this order.");
    }
    return v.getValue();
  }

  /**
   * Sets a variable that already exists in an active scope of the instance (or one it called) to a new
   * JSON value, only in that scope.
   */
  public VariableView set(Long processInstanceKey, String subject, long scopeKey, String name, String value,
      String operator) {
    if (value == null || value.isBlank() || value.length() > MAX_VALUE) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give the new value as JSON (up to " + MAX_VALUE + " characters).");
    }
    Object parsed;
    try {
      parsed = json.readValue(value, Object.class);
    } catch (JsonProcessingException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "The value is not valid JSON: text needs quotes (\"like this\"), numbers, true, false and null don't.");
    }
    if (READ_ONLY.containsKey(name)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " can't be changed: " + READ_ONLY.get(name) + ".");
    }
    View view = of(processInstanceKey);
    if (!view.available()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, view.message());
    }
    ScopeView scope = view.scopes().stream().filter(s -> s.scopeKey() == scopeKey).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No scope " + scopeKey + " in this order."));
    VariableView current = scope.variables().stream().filter(v -> v.name().equals(name)).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "No variable " + name + " in " + scope.name() + ": only existing variables can be changed here."));
    if (!scope.active()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, name + " can't be changed: " + current.readOnlyReason() + ".");
    }
    String normalized;
    try {
      normalized = json.writeValueAsString(parsed);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
    Map<String, Object> variables = new HashMap<>();
    variables.put(name, parsed);
    try {
      camunda.newSetVariablesCommand(scopeKey).variables(variables).local(true).send().join();
    } catch (ClientHttpException e) {
      if (e.code() == 404 || e.code() == 409) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Camunda refused: the scope has ended meanwhile (" + e.getMessage() + ").");
      }
      throw e;
    }
    recent.put(scopeKey + "|" + name, new Edited(normalized, Instant.now()));
    String detail = "Set " + name + " in " + scope.name() + ": " + shorten(current.value()) + " → " + shorten(normalized);
    log.save(new RepairEntity("REP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), subject,
        scope.processId(), scope.processInstanceKey(), "SET_VARIABLE", detail, operator));
    LOG.info("[variables] {} {} by {}", subject, detail, operator);
    return new VariableView(current.variableKey(), name, normalized, false, true, null);
  }

  private boolean belongs(Long root, Long processInstanceKey) {
    if (root == null || processInstanceKey == null) {
      return false;
    }
    List<ProcessInstance> instances = new ArrayList<>();
    collect(camunda.newProcessInstanceGetRequest(root).send().join(), instances);
    return instances.stream().anyMatch(i -> processInstanceKey.equals(i.getProcessInstanceKey()));
  }

  private void collect(ProcessInstance instance, List<ProcessInstance> instances) {
    instances.add(instance);
    if (instances.size() > 20) {
      return;
    }
    for (ProcessInstance child : camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(instance.getProcessInstanceKey()))
        .send().join().items()) {
      collect(child, instances);
    }
  }

  static String shorten(String value) {
    if (value == null) {
      return "null";
    }
    return value.length() <= 120 ? value : value.substring(0, 117) + "...";
  }
}
