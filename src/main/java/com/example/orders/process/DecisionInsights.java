package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.MatchedDecisionRule;
import io.camunda.client.api.search.response.DecisionDefinition;
import io.camunda.client.api.search.response.DecisionInstance;
import io.camunda.client.api.search.response.DecisionInstanceState;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * How the app's decisions are used: how often each was evaluated, which rules of its table matched
 * in the latest evaluations, the results it gave and the evaluations that failed. A rule that
 * never matches may be dead; a "no rule matched" count shows gaps in a table.
 *
 * <p>Camunda's decision instance search doesn't return the matched rules, so the latest evaluations
 * (a sample) are fetched one by one, in parallel, and the result is kept for 30 seconds.
 */
@Service
public class DecisionInsights {

  public static final int MAX_SAMPLE = 300;
  static final Duration CACHE_FOR = Duration.ofSeconds(30);
  static final String DMN_NS = "https://www.omg.org/spec/DMN/20191111/MODEL/";

  private final CamundaClient camunda;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  public DecisionInsights(CamundaClient camunda) {
    this.camunda = camunda;
  }

  private record Cached(Instant at, int sample, Insight insight) {}

  public record DecisionSummary(String decisionId, String name, int version, long evaluations, long failed,
      Instant lastEvaluatedAt) {}

  public record TableRule(String ruleId, int index, String description, List<String> inputs, List<String> outputs,
      int hits) {}

  public record ResultCount(String result, int count) {}

  public record Failure(Instant at, int version, String message, Long processInstanceKey) {}

  /**
   * {@code rules}: the newest version's table rows with their hits in the sample;
   * {@code olderRuleHits}: hits of rules the newest version no longer has.
   */
  public record Insight(String decisionId, String name, int version, String hitPolicy, List<String> inputLabels,
      List<String> outputLabels, long evaluations, long failed, int sampled, Instant sampleFrom, Instant sampleTo,
      Map<Integer, Integer> sampledVersions, List<TableRule> rules, Map<String, Integer> olderRuleHits, int noMatch,
      List<ResultCount> results, List<Failure> failures) {}

  /** The newest version of every decision, with how often it was evaluated. */
  public List<DecisionSummary> list() {
    Map<String, DecisionDefinition> newest = newestDefinitions();
    Map<String, CompletableFuture<Long>> total = new LinkedHashMap<>();
    Map<String, CompletableFuture<Long>> failed = new LinkedHashMap<>();
    Map<String, CompletableFuture<Instant>> last = new LinkedHashMap<>();
    for (String id : newest.keySet()) {
      total.put(id, camunda.newDecisionInstanceSearchRequest()
          .filter(f -> f.decisionDefinitionId(id)).page(p -> p.limit(1)).send().toCompletableFuture()
          .thenApply(r -> r.page().totalItems() == null ? 0L : r.page().totalItems()));
      failed.put(id, camunda.newDecisionInstanceSearchRequest()
          .filter(f -> f.decisionDefinitionId(id).state(DecisionInstanceState.FAILED)).page(p -> p.limit(1))
          .send().toCompletableFuture()
          .thenApply(r -> r.page().totalItems() == null ? 0L : r.page().totalItems()));
      last.put(id, camunda.newDecisionInstanceSearchRequest()
          .filter(f -> f.decisionDefinitionId(id)).sort(s -> s.evaluationDate().desc()).page(p -> p.limit(1))
          .send().toCompletableFuture()
          .thenApply(r -> r.items().isEmpty() ? null : instant(r.items().get(0).getEvaluationDate())));
    }
    return newest.values().stream()
        .map(d -> new DecisionSummary(d.getDmnDecisionId(), d.getDmnDecisionName(), d.getVersion(),
            total.get(d.getDmnDecisionId()).join(), failed.get(d.getDmnDecisionId()).join(),
            last.get(d.getDmnDecisionId()).join()))
        .sorted(Comparator.comparing(DecisionSummary::evaluations).reversed().thenComparing(DecisionSummary::decisionId))
        .toList();
  }

  public Insight insight(String decisionId, int sample) {
    Cached c = cache.get(decisionId);
    if (c != null && c.sample() == sample && c.at().isAfter(Instant.now().minus(CACHE_FOR))) {
      return c.insight();
    }
    Insight fresh = load(decisionId, sample);
    cache.put(decisionId, new Cached(Instant.now(), sample, fresh));
    return fresh;
  }

  private Insight load(String decisionId, int sample) {
    DecisionDefinition newest = newestDefinitions().get(decisionId);
    if (newest == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No decision " + decisionId + ".");
    }
    Table table = table(camunda.newDecisionRequirementsGetXmlRequest(newest.getDecisionRequirementsKey()).send().join(),
        decisionId);

    long evaluations = total(camunda.newDecisionInstanceSearchRequest().filter(f -> f.decisionDefinitionId(decisionId))
        .page(p -> p.limit(1)).send().join());
    long failedTotal = total(camunda.newDecisionInstanceSearchRequest()
        .filter(f -> f.decisionDefinitionId(decisionId).state(DecisionInstanceState.FAILED))
        .page(p -> p.limit(1)).send().join());
    List<DecisionInstance> latest = camunda.newDecisionInstanceSearchRequest()
        .filter(f -> f.decisionDefinitionId(decisionId))
        .sort(s -> s.evaluationDate().desc())
        .page(p -> p.limit(sample))
        .send().join().items();
    // The search leaves out the matched rules: get each evaluation (in parallel)
    List<CompletableFuture<DecisionInstance>> details = latest.stream()
        .map(d -> d.getState() == DecisionInstanceState.FAILED
            ? CompletableFuture.completedFuture(d)
            : camunda.newDecisionInstanceGetRequest(d.getDecisionInstanceId()).send().toCompletableFuture()
                .exceptionally(e -> d))
        .toList();

    Map<String, Integer> hits = new HashMap<>();
    Map<String, Integer> results = new HashMap<>();
    Map<Integer, Integer> versions = new java.util.TreeMap<>(Comparator.reverseOrder());
    List<Failure> failures = new ArrayList<>();
    int noMatch = 0;
    for (var future : details) {
      DecisionInstance d = future.join();
      versions.merge(d.getDecisionDefinitionVersion(), 1, Integer::sum);
      if (d.getState() == DecisionInstanceState.FAILED) {
        failures.add(new Failure(instant(d.getEvaluationDate()), d.getDecisionDefinitionVersion(), d.getEvaluationFailure(),
            d.getProcessInstanceKey() == null || d.getProcessInstanceKey() < 0 ? null : d.getProcessInstanceKey()));
        continue;
      }
      List<MatchedDecisionRule> matched = d.getMatchedRules() == null ? List.of() : d.getMatchedRules();
      if (table.rules().isEmpty()) {
        // Not a decision table (a literal expression): there are no rules to count
      } else if (matched.isEmpty()) {
        noMatch++;
      }
      matched.forEach(m -> hits.merge(m.getRuleId(), 1, Integer::sum));
      results.merge(d.getResult() == null ? "null" : d.getResult(), 1, Integer::sum);
    }

    List<TableRule> rules = table.rules().stream()
        .map(r -> new TableRule(r.ruleId(), r.index(), r.description(), r.inputs(), r.outputs(), hits.getOrDefault(r.ruleId(), 0)))
        .toList();
    Map<String, Integer> older = new LinkedHashMap<>();
    hits.forEach((ruleId, n) -> {
      if (table.rules().stream().noneMatch(r -> r.ruleId().equals(ruleId))) {
        older.put(ruleId, n);
      }
    });
    List<ResultCount> top = results.entrySet().stream()
        .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
        .limit(10)
        .map(e -> new ResultCount(e.getKey(), e.getValue()))
        .toList();
    return new Insight(decisionId, newest.getDmnDecisionName(), newest.getVersion(), table.hitPolicy(),
        table.inputLabels(), table.outputLabels(),
        evaluations, failedTotal, latest.size(),
        latest.isEmpty() ? null : instant(latest.get(latest.size() - 1).getEvaluationDate()),
        latest.isEmpty() ? null : instant(latest.get(0).getEvaluationDate()),
        versions, rules, older, noMatch, top, failures.stream().limit(10).toList());
  }

  private Map<String, DecisionDefinition> newestDefinitions() {
    Map<String, DecisionDefinition> newest = new LinkedHashMap<>();
    camunda.newDecisionDefinitionSearchRequest()
        .sort(s -> s.version().desc())
        .page(p -> p.limit(500))
        .send().join().items()
        .forEach(d -> newest.putIfAbsent(d.getDmnDecisionId(), d));
    return newest;
  }

  record Table(String hitPolicy, List<String> inputLabels, List<String> outputLabels, List<Row> rules) {}

  record Row(String ruleId, int index, String description, List<String> inputs, List<String> outputs) {}

  /** The decision table of one decision in a DRD; no rules if the decision isn't a table. */
  static Table table(String xml, String decisionId) {
    Document doc = parse(xml);
    NodeList decisions = doc.getElementsByTagNameNS(DMN_NS, "decision");
    for (int i = 0; i < decisions.getLength(); i++) {
      Element decision = (Element) decisions.item(i);
      if (!decisionId.equals(decision.getAttribute("id"))) {
        continue;
      }
      List<Element> tables = children(decision, "decisionTable");
      if (tables.isEmpty()) {
        return new Table("LITERAL_EXPRESSION", List.of(), List.of(), List.of());
      }
      Element t = tables.get(0);
      String hitPolicy = t.getAttribute("hitPolicy").isBlank() ? "UNIQUE" : t.getAttribute("hitPolicy");
      if (!t.getAttribute("aggregation").isBlank()) {
        hitPolicy += " " + t.getAttribute("aggregation");
      }
      List<String> inputs = children(t, "input").stream()
          .map(e -> !e.getAttribute("label").isBlank() ? e.getAttribute("label") : text(children(e, "inputExpression")))
          .toList();
      List<String> outputs = children(t, "output").stream()
          .map(e -> !e.getAttribute("label").isBlank() ? e.getAttribute("label") : e.getAttribute("name"))
          .toList();
      List<Row> rows = new ArrayList<>();
      List<Element> rules = children(t, "rule");
      for (int r = 0; r < rules.size(); r++) {
        Element rule = rules.get(r);
        List<Element> description = children(rule, "description");
        rows.add(new Row(rule.getAttribute("id"), r + 1,
            description.isEmpty() ? null : description.get(0).getTextContent().trim(),
            children(rule, "inputEntry").stream().map(e -> text(List.of(e))).toList(),
            children(rule, "outputEntry").stream().map(e -> text(List.of(e))).toList()));
      }
      return new Table(hitPolicy, inputs, outputs, rows);
    }
    throw new IllegalStateException("The DRD has no decision " + decisionId);
  }

  /** What one decision of a DRD reads: its input (or literal) expressions, and the decisions it requires. */
  record Expressions(List<String> expressions, List<String> outputs, List<String> requires) {}

  /** The decisions of a DRD by id. */
  static Map<String, Expressions> expressions(String xml) {
    Map<String, Expressions> result = new LinkedHashMap<>();
    NodeList decisions = parse(xml).getElementsByTagNameNS(DMN_NS, "decision");
    for (int i = 0; i < decisions.getLength(); i++) {
      Element decision = (Element) decisions.item(i);
      List<String> read = new ArrayList<>();
      List<String> outputs = new ArrayList<>();
      for (Element table : children(decision, "decisionTable")) {
        children(table, "input").forEach(e -> read.add(text(children(e, "inputExpression"))));
        // A cell can read variables too, e.g. an output "cost * 2"
        children(table, "rule").forEach(rule -> children(rule, "outputEntry").forEach(e -> read.add(text(List.of(e)))));
        children(table, "output").forEach(e -> outputs.add(e.getAttribute("name")));
      }
      children(decision, "literalExpression").forEach(e -> read.add(text(List.of(e))));
      children(decision, "variable").forEach(e -> outputs.add(e.getAttribute("name")));
      List<String> requires = children(decision, "informationRequirement").stream()
          .flatMap(r -> children(r, "requiredDecision").stream())
          .map(r -> r.getAttribute("href").replaceFirst("^#", "")).toList();
      result.put(decision.getAttribute("id"), new Expressions(read, outputs, requires));
    }
    return result;
  }

  private static String text(List<Element> holders) {
    if (holders.isEmpty()) {
      return "";
    }
    List<Element> text = children(holders.get(0), "text");
    return text.isEmpty() ? "" : text.get(0).getTextContent().trim();
  }

  private static List<Element> children(Element parent, String name) {
    List<Element> result = new ArrayList<>();
    for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && DMN_NS.equals(e.getNamespaceURI()) && name.equals(e.getLocalName())) {
        result.add(e);
      }
    }
    return result;
  }

  private static Document parse(String xml) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setExpandEntityReferences(false);
      return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException("Could not read the DMN: " + e.getMessage(), e);
    }
  }

  private static long total(io.camunda.client.api.search.response.SearchResponse<DecisionInstance> r) {
    return r.page().totalItems() == null ? 0 : r.page().totalItems();
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}
