package com.example.orders.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.Variable;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Finds process instances of every process by a variable's value ("which instances have
 * customerEmail anna@example.com?", "where does ORD-1234 appear?"), the way Operate's variable
 * filter does: a variable search, then the instances it found, then the order, return, case or
 * subscription each belongs to.
 */
@Service
public class InstanceFinder {

  public enum Match { EXACT, CONTAINS }

  static final int VARIABLE_SAMPLE = 500;
  static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
  static final Pattern JSON_LITERAL = Pattern.compile("true|false|null|-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?");
  /** The variable that names what an instance is about, per process; the first one found wins otherwise. */
  static final Map<String, String> SUBJECT_VARIABLE = Map.ofEntries(
      Map.entry("order-process", "orderId"), Map.entry("shipping-process", "orderId"), Map.entry("return-process", "returnId"),
      Map.entry("support-case", "caseId"), Map.entry("support-case-ai", "caseId"),
      Map.entry("subscription-process", "subscriptionId"),
      Map.entry("recall-process", "recallId"), Map.entry("restock-process", "sku"), Map.entry("waitlist-process", "waitlistId"),
      Map.entry("feedback-process", "orderId"), Map.entry("scheduled-order", "scheduleId"),
      Map.entry("webhook-delivery", "deliveryId"), Map.entry("stock-count", "countId"),
      Map.entry("ops-digest", "digestId"));
  static final Map<String, String> SUBJECT_TYPE = Map.ofEntries(
      Map.entry("orderId", "ORDER"), Map.entry("returnId", "RETURN"), Map.entry("caseId", "CASE"),
      Map.entry("subscriptionId", "SUBSCRIPTION"), Map.entry("recallId", "RECALL"), Map.entry("sku", "PRODUCT"),
      Map.entry("waitlistId", "WAITLIST"), Map.entry("scheduleId", "SCHEDULE"),
      Map.entry("deliveryId", "WEBHOOK"), Map.entry("countId", "STOCK_COUNT"),
      Map.entry("digestId", "DIGEST"));

  private final CamundaClient camunda;
  private final ObjectMapper json = new ObjectMapper();

  public InstanceFinder(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public record Hit(String name, String value, boolean truncated, long scopeKey, boolean local) {}

  public record Found(String processId, long processInstanceKey, Integer version, String state, boolean incident,
      OffsetDateTime startDate, OffsetDateTime endDate, Long parentProcessInstanceKey, String subjectType,
      String subjectId, List<Hit> hits) {}

  public record Result(String name, String value, Match match, String searchedValue, List<Found> instances,
      long variablesMatched, boolean moreVariables, long instancesMatched) {}

  public Result find(String name, String value, Match match, ProcessInstanceState state, String processId,
      int limit) {
    if (value == null || value.isBlank() || value.length() > 200) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give a value of 1 to 200 characters.");
    }
    if (name != null && !name.isBlank() && !NAME.matcher(name).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Not a variable name: " + name);
    }
    if (processId != null && !OpsProcessService.PROCESSES.contains(processId)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown process: " + processId);
    }
    String searched = match == Match.EXACT ? jsonValue(value.trim()) : "*" + escapeLike(value) + "*";
    String variableName = name == null || name.isBlank() ? null : name;
    Consumer<StringProperty> valueFilter = match == Match.EXACT ? v -> v.eq(searched) : v -> v.like(searched);

    List<ProcessInstance> shown;
    Map<Long, List<Variable>> byInstance = new HashMap<>();
    long instancesMatched;
    long totalVariables;
    boolean moreVariables;
    if (variableName != null) {
      // With a name, the process instance search filters by the variable itself: exact totals and
      // the state and process filters apply before the limit
      var page = camunda.newProcessInstanceSearchRequest()
          .filter(f -> {
            f.variables(List.of(vf -> vf.name(variableName).value(valueFilter)));
            if (state != null) {
              f.state(state);
            }
            if (processId != null) {
              f.processDefinitionId(processId);
            }
          })
          .sort(s -> s.startDate().desc())
          .page(p -> p.limit(limit))
          .send().join();
      shown = page.items();
      instancesMatched = page.page() == null || page.page().totalItems() == null ? shown.size() : page.page().totalItems();
      List<Long> keys = shown.stream().map(ProcessInstance::getProcessInstanceKey).toList();
      if (!keys.isEmpty()) {
        camunda.newVariableSearchRequest()
            .filter(f -> f.processInstanceKey(k -> k.in(keys)).name(variableName).value(valueFilter))
            .page(p -> p.limit(VARIABLE_SAMPLE))
            .send().join().items()
            .forEach(v -> byInstance.computeIfAbsent(v.getProcessInstanceKey(), k -> new ArrayList<>()).add(v));
      }
      totalVariables = byInstance.values().stream().mapToLong(List::size).sum();
      moreVariables = false;
    } else {
      // Any variable: search the variables first, then their instances (the first 500 variables)
      var variables = camunda.newVariableSearchRequest()
          .filter(f -> f.value(valueFilter))
          .page(p -> p.limit(VARIABLE_SAMPLE))
          .send().join();
      List<Variable> matched = variables.items();
      totalVariables = variables.page() == null || variables.page().totalItems() == null
          ? matched.size() : variables.page().totalItems();
      moreVariables = totalVariables > matched.size();
      matched.forEach(v -> byInstance.computeIfAbsent(v.getProcessInstanceKey(), k -> new ArrayList<>()).add(v));
      if (byInstance.isEmpty()) {
        return new Result(null, value, match, searched, List.of(), 0, false, 0);
      }
      List<Long> keys = new ArrayList<>(byInstance.keySet());
      List<ProcessInstance> instances = camunda.newProcessInstanceSearchRequest()
          .filter(f -> {
            f.processInstanceKey(k -> k.in(keys));
            if (state != null) {
              f.state(state);
            }
            if (processId != null) {
              f.processDefinitionId(processId);
            }
          })
          .sort(s -> s.startDate().desc())
          .page(p -> p.limit(keys.size()))
          .send().join().items();
      instancesMatched = instances.size();
      shown = instances.stream().limit(limit).toList();
    }

    Map<Long, Map<String, String>> subjects = subjects(shown);
    List<Found> found = new ArrayList<>();
    for (ProcessInstance pi : shown) {
      long key = pi.getProcessInstanceKey();
      Map<String, String> ids = new HashMap<>(subjects.getOrDefault(key, Map.of()));
      if (pi.getParentProcessInstanceKey() != null) {
        subjects.getOrDefault(pi.getParentProcessInstanceKey(), Map.of()).forEach(ids::putIfAbsent);
      }
      String subjectVar = subjectVariable(pi.getProcessDefinitionId(), ids);
      found.add(new Found(pi.getProcessDefinitionId(), key, pi.getProcessDefinitionVersion(),
          String.valueOf(pi.getState()), Boolean.TRUE.equals(pi.getHasIncident()), pi.getStartDate(),
          pi.getEndDate(), pi.getParentProcessInstanceKey(),
          subjectVar == null ? null : SUBJECT_TYPE.get(subjectVar), subjectVar == null ? null : ids.get(subjectVar),
          byInstance.getOrDefault(key, List.of()).stream()
              .sorted(Comparator.comparing(Variable::getName))
              .map(v -> new Hit(v.getName(), shorten(v.getValue()), Boolean.TRUE.equals(v.isTruncated()),
                  v.getScopeKey(), !v.getScopeKey().equals(v.getProcessInstanceKey())))
              .toList()));
    }
    return new Result(variableName, value, match, searched, found, totalVariables, moreVariables, instancesMatched);
  }

  /** orderId, returnId, ... of the instances found and of their parents, from root-scope variables. */
  private Map<Long, Map<String, String>> subjects(List<ProcessInstance> instances) {
    Set<Long> keys = new LinkedHashSet<>();
    instances.forEach(pi -> {
      keys.add(pi.getProcessInstanceKey());
      if (pi.getParentProcessInstanceKey() != null) {
        keys.add(pi.getParentProcessInstanceKey());
      }
    });
    if (keys.isEmpty()) {
      return Map.of();
    }
    List<Long> keyList = new ArrayList<>(keys);
    List<String> names = new ArrayList<>(SUBJECT_TYPE.keySet());
    Map<Long, Map<String, String>> result = new HashMap<>();
    camunda.newVariableSearchRequest()
        .filter(f -> f.processInstanceKey(k -> k.in(keyList)).name(n -> n.in(names)))
        .page(p -> p.limit(Math.min(1000, keyList.size() * names.size())))
        .send().join().items().stream()
        .filter(v -> v.getScopeKey().equals(v.getProcessInstanceKey()))
        .forEach(v -> result.computeIfAbsent(v.getProcessInstanceKey(), k -> new HashMap<>())
            .put(v.getName(), unquote(v.getValue())));
    return result;
  }

  static String subjectVariable(String processId, Map<String, String> ids) {
    String preferred = SUBJECT_VARIABLE.get(processId);
    if (preferred != null && ids.containsKey(preferred)) {
      return preferred;
    }
    return List.of("orderId", "returnId", "caseId", "subscriptionId", "recallId").stream()
        .filter(ids::containsKey).findFirst().orElse(null);
  }

  /**
   * Variable values are stored as JSON: a number, true/false/null, an object or a quoted text match
   * as typed; anything else is searched as text ("anna@example.com" -> "\"anna@example.com\"").
   */
  String jsonValue(String typed) {
    if (JSON_LITERAL.matcher(typed).matches() || typed.startsWith("\"") || typed.startsWith("{")
        || typed.startsWith("[")) {
      try {
        return json.writeValueAsString(json.readTree(typed));
      } catch (JsonProcessingException e) {
        // not valid JSON after all: search it as text
      }
    }
    try {
      return json.writeValueAsString(typed);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The search's wildcards are * and ?; a typed * or ? is meant literally. */
  static String escapeLike(String typed) {
    return typed.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
  }

  static String unquote(String jsonValue) {
    return jsonValue != null && jsonValue.length() >= 2 && jsonValue.startsWith("\"") && jsonValue.endsWith("\"")
        ? jsonValue.substring(1, jsonValue.length() - 1) : jsonValue;
  }

  private static String shorten(String value) {
    return value == null || value.length() <= 300 ? value : value.substring(0, 297) + "...";
  }

}
