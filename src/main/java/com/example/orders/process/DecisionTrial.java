package com.example.orders.process;

import com.example.orders.order.OrderRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.EvaluateDecisionResponse;
import io.camunda.client.api.response.EvaluatedDecision;
import io.camunda.client.api.search.response.DecisionDefinition;
import io.camunda.client.api.search.response.DecisionInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Trying a decision with inputs of your own, on any version of it, without a process instance
 * ({@code newEvaluateDecisionCommand} with a decision key). Two versions can be evaluated with the
 * same inputs, to see what a changed table would have decided. The inputs start with the real
 * variables of a process instance that evaluated the decision: the latest one, or an order's.
 */
@Service
public class DecisionTrial {

  static final int VERSIONS = 100;
  static final int LATEST = 20;

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final ObjectMapper json;

  public DecisionTrial(CamundaClient camunda, OrderRepository orders, ObjectMapper json) {
    this.camunda = camunda;
    this.orders = orders;
    this.json = json;
  }

  /** A variable the decision (or one it requires) reads, and the expressions that read it. */
  public record Variable(String name, List<String> usedIn) {}

  /** {@code from}: the process instance the example values come from, null when no process evaluated it yet. */
  public record Form(String decisionId, String name, List<Integer> versions, List<Variable> variables,
      Map<String, JsonNode> example, Long from, Integer fromVersion) {}

  public record Value(String name, String value) {}

  public record Rule(String ruleId, int index, List<Value> outputs) {}

  /** One evaluated decision: the required ones come first, the one that was asked for last. */
  public record Step(String decisionId, String name, List<Value> inputs, List<Rule> rules, String output) {}

  public record Run(int version, String output, String failedDecisionId, String failure, List<Step> decisions) {}

  /** {@code same}: whether two runs gave the same output; null for one run. */
  public record Result(String decisionId, List<Run> runs, Boolean same) {}

  /** The versions and variables to fill in, with the values of the latest evaluation or of an order's. */
  public Form form(String decisionId, String orderId) {
    List<DecisionDefinition> versions = versions(decisionId);
    DecisionDefinition newest = versions.get(0);
    List<Variable> variables = variables(
        camunda.newDecisionRequirementsGetXmlRequest(newest.getDecisionRequirementsKey()).send().join(), decisionId);

    DecisionInstance source = orderId == null ? latest(decisionId) : ofOrder(decisionId, orderId);
    Map<String, JsonNode> example = new LinkedHashMap<>();
    variables.forEach(v -> example.put(v.name(), JsonNodeFactory.instance.nullNode()));
    if (source != null && !variables.isEmpty()) {
      List<String> names = variables.stream().map(Variable::name).toList();
      camunda.newVariableSearchRequest()
          .filter(f -> f.processInstanceKey(source.getProcessInstanceKey()).name(n -> n.in(names)))
          .page(p -> p.limit(500))
          .send().join().items().stream()
          // the process instance's own value, not a copy inside one of its elements
          .filter(v -> v.getScopeKey().equals(v.getProcessInstanceKey()) && !Boolean.TRUE.equals(v.isTruncated()))
          .forEach(v -> example.put(v.getName(), read(v.getValue())));
    }
    return new Form(decisionId, newest.getDmnDecisionName(), versions.stream().map(DecisionDefinition::getVersion).toList(),
        variables, example, source == null ? null : source.getProcessInstanceKey(),
        source == null ? null : source.getDecisionDefinitionVersion());
  }

  /** Evaluates the version (null: the newest), and {@code compareWith} too when it is given. */
  public Result run(String decisionId, Integer version, Integer compareWith, Map<String, Object> variables) {
    List<DecisionDefinition> versions = versions(decisionId);
    Set<DecisionDefinition> picked = new LinkedHashSet<>();
    picked.add(version == null ? versions.get(0) : version(versions, version));
    if (compareWith != null) {
      picked.add(version(versions, compareWith));
    }
    List<Run> runs = picked.stream().map(d -> evaluate(d, variables)).toList();
    return new Result(decisionId, runs, runs.size() < 2 ? null
        : runs.stream().allMatch(r -> r.failure() == null) && same(runs.get(0).output(), runs.get(1).output()));
  }

  private Run evaluate(DecisionDefinition d, Map<String, Object> variables) {
    EvaluateDecisionResponse r = camunda.newEvaluateDecisionCommand()
        .decisionKey(d.getDecisionKey())
        .variables(variables)
        .send().join();
    boolean failed = r.getFailureMessage() != null && !r.getFailureMessage().isBlank();
    return new Run(d.getVersion(), failed ? null : r.getDecisionOutput(), failed ? r.getFailedDecisionId() : null,
        failed ? r.getFailureMessage() : null, r.getEvaluatedDecisions().stream().map(DecisionTrial::step).toList());
  }

  private static Step step(EvaluatedDecision d) {
    return new Step(d.getDecisionId(), d.getDecisionName(),
        d.getEvaluatedInputs() == null ? List.of()
            : d.getEvaluatedInputs().stream().map(i -> new Value(i.getInputName(), i.getInputValue())).toList(),
        d.getMatchedRules() == null ? List.of() : d.getMatchedRules().stream()
            .map(m -> new Rule(m.getRuleId(), m.getRuleIndex(), m.getEvaluatedOutputs().stream()
                .map(o -> new Value(o.getOutputName(), o.getOutputValue())).toList()))
            .toList(),
        d.getDecisionOutput());
  }

  /** The same JSON value, whatever the order of its fields. */
  private boolean same(String a, String b) {
    return Objects.equals(a, b) || Objects.equals(read(a), read(b));
  }

  private JsonNode read(String value) {
    try {
      return value == null ? JsonNodeFactory.instance.nullNode() : json.readTree(value);
    } catch (Exception e) {
      return JsonNodeFactory.instance.textNode(value);
    }
  }

  /** Newest first. */
  private List<DecisionDefinition> versions(String decisionId) {
    List<DecisionDefinition> found = camunda.newDecisionDefinitionSearchRequest()
        .filter(f -> f.decisionDefinitionId(decisionId))
        .sort(s -> s.version().desc())
        .page(p -> p.limit(VERSIONS))
        .send().join().items();
    if (found.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No decision " + decisionId + ".");
    }
    return found;
  }

  private static DecisionDefinition version(List<DecisionDefinition> versions, int version) {
    return versions.stream().filter(d -> d.getVersion() == version).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "No version " + version + " of " + versions.get(0).getDmnDecisionId() + "."));
  }

  /** The latest evaluation by a process: one made without a process (a preview) keeps no variables. */
  private DecisionInstance latest(String decisionId) {
    return camunda.newDecisionInstanceSearchRequest()
        .filter(f -> f.decisionDefinitionId(decisionId))
        .sort(s -> s.evaluationDate().desc())
        .page(p -> p.limit(LATEST))
        .send().join().items().stream()
        .filter(d -> d.getProcessInstanceKey() != null && d.getProcessInstanceKey() > 0)
        .findFirst().orElse(null);
  }

  /** The order's latest evaluation, in its own instance or in one it called (shipping). */
  private DecisionInstance ofOrder(String decisionId, String orderId) {
    Long instance = orders.findById(orderId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No order " + orderId + "."))
        .getProcessInstanceKey();
    List<Long> keys = new ArrayList<>();
    if (instance != null) {
      keys.add(instance);
      camunda.newProcessInstanceSearchRequest().filter(f -> f.parentProcessInstanceKey(instance))
          .page(p -> p.limit(50)).send().join().items().stream()
          .map(ProcessInstance::getProcessInstanceKey).forEach(keys::add);
    }
    return keys.stream()
        .flatMap(key -> camunda.newDecisionInstanceSearchRequest()
            .filter(f -> f.decisionDefinitionId(decisionId).processInstanceKey(key))
            .sort(s -> s.evaluationDate().desc())
            .page(p -> p.limit(1))
            .send().join().items().stream())
        .max(java.util.Comparator.comparing(DecisionInstance::getEvaluationDate))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "Order " + orderId + " did not evaluate " + decisionId + " (yet)."));
  }

  /**
   * The variables a decision needs: what its input expressions read, and those of the decisions it
   * requires, without the results the required decisions hand over.
   */
  static List<Variable> variables(String xml, String decisionId) {
    Map<String, DecisionInsights.Expressions> graph = DecisionInsights.expressions(xml);
    Map<String, List<String>> usedIn = new LinkedHashMap<>();
    Set<String> results = new LinkedHashSet<>();
    Set<String> seen = new LinkedHashSet<>();
    collect(graph, decisionId, seen, usedIn);
    // A required decision's result is there under its id, and (with one output) read by the output's name
    seen.stream().filter(id -> !id.equals(decisionId)).forEach(id -> {
      results.add(id);
      results.addAll(graph.get(id).outputs());
    });
    return usedIn.entrySet().stream().filter(e -> !results.contains(e.getKey()))
        .map(e -> new Variable(e.getKey(), List.copyOf(e.getValue()))).toList();
  }

  private static void collect(Map<String, DecisionInsights.Expressions> graph, String id, Set<String> seen,
      Map<String, List<String>> usedIn) {
    DecisionInsights.Expressions d = graph.get(id);
    if (d == null || !seen.add(id)) {
      return;
    }
    d.requires().forEach(r -> collect(graph, r, seen, usedIn));
    d.expressions().forEach(e -> names(e).forEach(n -> {
      List<String> where = usedIn.computeIfAbsent(n, k -> new ArrayList<>());
      if (!where.contains(e)) {
        where.add(e);
      }
    }));
  }

  private static final Pattern TEXT = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");
  /** FEEL functions whose name has a space: "upper case(x)" calls one, it doesn't read "upper". */
  private static final Pattern SPACED_FUNCTION = Pattern.compile(
      "\\b(?:upper case|lower case|string length|string join|substring before|substring after|starts with|ends with"
          + "|list contains|insert before|index of|distinct values|duplicate values|date and time|get entries"
          + "|get value|get or else|context put|context merge|day of week|day of year|week of year|month of year"
          + "|years and months duration|round up|round down|round half up|round half down|is defined)\\s*\\(");
  private static final Pattern NAME = Pattern.compile("(?<![\\w.])[A-Za-z_]\\w*(?!\\w)(?!\\s*\\()");
  private static final Set<String> WORDS = Set.of("if", "then", "else", "and", "or", "not", "in", "between", "null",
      "true", "false", "for", "return", "some", "every", "satisfies", "instance", "of", "function", "item", "partial");

  /** The variables a FEEL expression reads: "sum(items.quantity)" reads items. */
  static Collection<String> names(String feel) {
    String plain = SPACED_FUNCTION.matcher(TEXT.matcher(feel).replaceAll(" ")).replaceAll("f(");
    Set<String> names = new LinkedHashSet<>();
    Matcher m = NAME.matcher(plain);
    while (m.find()) {
      if (!WORDS.contains(m.group())) {
        names.add(m.group());
      }
    }
    return names;
  }
}
