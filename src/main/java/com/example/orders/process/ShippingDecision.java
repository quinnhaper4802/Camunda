package com.example.orders.process;

import com.example.orders.model.OrderItem;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.EvaluateDecisionResponse;
import io.camunda.client.api.response.EvaluatedDecisionInput;
import io.camunda.client.api.response.MatchedDecisionRule;
import io.camunda.client.api.search.response.DecisionInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * The shipping-carrier decision requirements graph from the app's side: evaluate it for a quote
 * (newEvaluateDecisionCommand, which returns every decision it evaluated), and explain what it
 * decided for an order (decision instance search on the order's shipping instance).
 */
@Service
public class ShippingDecision {

  public static final String DECISION_ID = "shipping-carrier";
  static final String SHIPPING_PROCESS = "shipping-process";

  private final CamundaClient camunda;
  private final ObjectMapper json;

  public ShippingDecision(CamundaClient camunda, ObjectMapper json) {
    this.camunda = camunda;
    this.json = json;
  }

  public record Choice(String carrier, String service, BigDecimal cost, Integer days) {}

  public record Value(String name, String value) {}

  /** One decision of the graph: what went in, which rule matched, what came out. */
  public record Step(String decisionId, String name, List<Value> inputs, String ruleId, Integer ruleIndex,
      List<Value> outputs) {}

  public record Explanation(Choice choice, List<Step> decisions) {}

  /** What shipping would cost: evaluates the graph without a process. */
  public Explanation quote(String country, boolean express, List<OrderItem> items) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("shippingCountry", country);
    variables.put("expressShipping", express);
    variables.put("items", items);
    EvaluateDecisionResponse response = camunda.newEvaluateDecisionCommand()
        .decisionId(DECISION_ID)
        .variables(variables)
        .send().join();
    List<Step> steps = response.getEvaluatedDecisions().stream()
        .map(d -> step(d.getDecisionId(), d.getDecisionName(), d.getEvaluatedInputs(), d.getMatchedRules()))
        .toList();
    return new Explanation(choice(response.getDecisionOutput()), steps);
  }

  /**
   * What "Choose carrier" decided for an order, rule by rule. Empty while the order hasn't reached
   * shipping yet (or the search data hasn't caught up).
   */
  public Optional<Explanation> forOrder(long orderInstanceKey) {
    Optional<ProcessInstance> shipping = camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(orderInstanceKey).processDefinitionId(SHIPPING_PROCESS))
        .send().join().items().stream()
        .max(Comparator.comparing(ProcessInstance::getStartDate, Comparator.nullsFirst(Comparator.naturalOrder())));
    if (shipping.isEmpty()) {
      return Optional.empty();
    }
    long child = shipping.get().getProcessInstanceKey();
    List<DecisionInstance> found = camunda.newDecisionInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(child))
        .send().join().items();
    if (found.isEmpty()) {
      return Optional.empty();
    }
    // The search leaves out inputs and rules: fetch each evaluated decision for those
    List<DecisionInstance> full = found.stream()
        .sorted(Comparator.comparing(DecisionInstance::getDecisionInstanceId))
        .map(d -> camunda.newDecisionInstanceGetRequest(d.getDecisionInstanceId()).send().join())
        .toList();
    String output = full.stream().filter(d -> DECISION_ID.equals(d.getDecisionDefinitionId()))
        .map(DecisionInstance::getResult).findFirst().orElse(null);
    List<Step> steps = full.stream()
        .map(d -> step(d.getDecisionDefinitionId(), d.getDecisionDefinitionName(), d.getEvaluatedInputs(),
            d.getMatchedRules()))
        .toList();
    return Optional.of(new Explanation(choice(output), steps));
  }

  private static Step step(String id, String name, List<EvaluatedDecisionInput> inputs,
      List<MatchedDecisionRule> rules) {
    MatchedDecisionRule rule = rules == null || rules.isEmpty() ? null : rules.get(0);
    return new Step(id, name,
        inputs == null ? List.of() : inputs.stream().map(i -> new Value(i.getInputName(), i.getInputValue())).toList(),
        rule == null ? null : rule.getRuleId(),
        rule == null ? null : rule.getRuleIndex(),
        rule == null ? List.of() : rule.getEvaluatedOutputs().stream()
            .map(o -> new Value(o.getOutputName(), o.getOutputValue())).toList());
  }

  /** The decision's result is a JSON context: {"carrier": ..., "service": ..., "cost": ..., "days": ...}. */
  Choice choice(String output) {
    if (output == null || output.isBlank() || "null".equals(output)) {
      return null;
    }
    try {
      Map<String, Object> m = json.readValue(output, new TypeReference<Map<String, Object>>() {});
      return new Choice((String) m.get("carrier"), (String) m.get("service"),
          m.get("cost") == null ? null : new BigDecimal(m.get("cost").toString()),
          m.get("days") instanceof Number n ? n.intValue() : null);
    } catch (Exception e) {
      throw new IllegalStateException("Unexpected result of " + DECISION_ID + ": " + output, e);
    }
  }
}
