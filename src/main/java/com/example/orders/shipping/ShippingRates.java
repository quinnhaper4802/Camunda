package com.example.orders.shipping;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.Decision;
import io.camunda.client.api.search.response.DecisionDefinition;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The shipping rates are the results of the "Carrier and cost" decision table (shipping-carrier
 * DMN). Changing them means deploying the edited DMN as a new version: running orders that already
 * chose a carrier keep their cost, and every carrier chosen from then on uses the new version (the
 * business rule task calls the latest version). Earlier versions can be deployed again.
 */
@Service
public class ShippingRates {

  public static final String DECISION_ID = "shipping-carrier";
  static final String TABLE_ID = "DecisionTable_ShippingCarrier";
  static final String RESOURCE_NAME = "shipping-carrier.dmn";
  static final String DMN_NS = "https://www.omg.org/spec/DMN/20191111/MODEL/";
  static final Pattern LABEL = Pattern.compile("[\\p{L}0-9 &.'+-]{1,30}");
  static final BigDecimal MAX_COST = new BigDecimal("999.99");
  static final int MAX_DAYS = 60;

  private final CamundaClient camunda;
  private final RateChangeRepository changes;
  /** The version this app deployed last: Camunda's search data shows it only a few seconds later. */
  private volatile Deployed lastDeployed;

  public ShippingRates(CamundaClient camunda, RateChangeRepository changes) {
    this.camunda = camunda;
    this.changes = changes;
  }

  private record Deployed(int version, long decisionKey, String xml) {}

  /** One row of the table: when it matches (fixed here) and what it gives (editable). */
  public record Rule(String ruleId, int index, String description, String zone, String size, String express,
      String carrier, String service, BigDecimal cost, int days) {}

  public record Rates(int version, long decisionKey, List<Rule> rules) {}

  public record RuleChange(String ruleId, String carrier, String service, BigDecimal cost, Integer days) {}

  public record VersionView(int version, long decisionKey, boolean current, String operator, String note,
      List<String> changes, Integer restoredFrom, Instant deployedAt, String source) {}

  public Rates current() {
    Deployed d = latest();
    return new Rates(d.version(), d.decisionKey(), parse(d.xml()));
  }

  /** The newest DMN as Camunda has it, for Camunda Modeler or to put back into the project. */
  public String currentXml() {
    return latest().xml();
  }

  public List<VersionView> versions(int limit) {
    Deployed newest = latest();
    Map<Integer, VersionView> byVersion = new LinkedHashMap<>();
    Map<Long, RateChangeEntity> ours = new LinkedHashMap<>();
    changes.findAll(Sort.by(Sort.Direction.DESC, "version")).forEach(c -> ours.put(c.getDecisionKey(), c));
    if (newest.version() > 0 && ours.containsKey(newest.decisionKey())) {
      byVersion.put(newest.version(), view(newest.version(), newest.decisionKey(), newest, ours.get(newest.decisionKey())));
    }
    for (DecisionDefinition d : camunda.newDecisionDefinitionSearchRequest()
        .filter(f -> f.decisionDefinitionId(DECISION_ID))
        .sort(s -> s.version().desc())
        .page(p -> p.limit(limit))
        .send().join().items()) {
      byVersion.putIfAbsent(d.getVersion(), view(d.getVersion(), d.getDecisionKey(), newest, ours.get(d.getDecisionKey())));
    }
    return byVersion.values().stream()
        .sorted((a, b) -> Integer.compare(b.version(), a.version()))
        .limit(limit)
        .toList();
  }

  private VersionView view(int version, long key, Deployed newest, RateChangeEntity change) {
    return change == null
        ? new VersionView(version, key, version == newest.version(), null, null, List.of(), null, null, "FILE")
        : new VersionView(version, key, version == newest.version(), change.getOperator(), change.getNote(),
            List.of(change.getSummary().split("\n")), change.getRestoredFrom(), change.getCreatedAt(),
            change.getRestoredFrom() != null ? "RESTORED" : "EDITOR");
  }

  /**
   * Deploys the newest DMN with these rules' results changed, as a new version.
   *
   * @param baseVersion the version the changes were made on: if someone deployed another version
   *     since, the call fails with 409 instead of silently undoing their change
   */
  public synchronized Rates update(int baseVersion, List<RuleChange> ruleChanges, String note, String operator) {
    Deployed base = latest();
    requireBase(baseVersion, base);
    Document doc = document(base.xml());
    Map<String, Rule> before = new LinkedHashMap<>();
    parse(base.xml()).forEach(r -> before.put(r.ruleId(), r));
    List<String> summary = new ArrayList<>();
    for (RuleChange change : ruleChanges) {
      Rule rule = before.get(change.ruleId());
      if (rule == null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No rule " + change.ruleId() + " in the table.");
      }
      Rule after = validate(rule, change);
      List<String> diff = new ArrayList<>();
      if (!after.carrier().equals(rule.carrier())) diff.add("carrier " + rule.carrier() + " -> " + after.carrier());
      if (!after.service().equals(rule.service())) diff.add("service " + rule.service() + " -> " + after.service());
      if (after.cost().compareTo(rule.cost()) != 0) diff.add("cost " + money(rule.cost()) + " -> " + money(after.cost()));
      if (after.days() != rule.days()) diff.add("days " + rule.days() + " -> " + after.days());
      if (diff.isEmpty()) {
        continue;
      }
      List<Element> outputs = outputEntries(ruleElement(doc, rule.ruleId()));
      text(outputs.get(0), quoted(after.carrier()));
      text(outputs.get(1), quoted(after.service()));
      text(outputs.get(2), money(after.cost()));
      text(outputs.get(3), String.valueOf(after.days()));
      summary.add(label(rule) + ": " + String.join(", ", diff));
    }
    if (summary.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Nothing changed.");
    }
    return deploy(serialize(doc), String.join("\n", summary), note, operator, null);
  }

  /** Deploys an earlier version's DMN again, as the newest version. */
  public synchronized Rates restore(int version, int baseVersion, String note, String operator) {
    Deployed base = latest();
    requireBase(baseVersion, base);
    if (version == base.version()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Version " + version + " is already the newest.");
    }
    DecisionDefinition old = camunda.newDecisionDefinitionSearchRequest()
        .filter(f -> f.decisionDefinitionId(DECISION_ID).version(version))
        .send().join().items().stream().findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No version " + version + "."));
    String xml = camunda.newDecisionRequirementsGetXmlRequest(old.getDecisionRequirementsKey()).send().join();
    if (Objects.equals(parse(xml), parse(base.xml()))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Version " + version + " has the same rates as the newest version " + base.version() + ".");
    }
    Map<String, Rule> now = new LinkedHashMap<>();
    parse(base.xml()).forEach(r -> now.put(r.ruleId(), r));
    List<String> summary = new ArrayList<>();
    for (Rule r : parse(xml)) {
      Rule n = now.get(r.ruleId());
      if (n == null || !n.equals(r)) {
        summary.add(label(r) + ": " + r.carrier() + " " + r.service() + ", " + money(r.cost()) + ", " + r.days() + " days"
            + (n == null ? "" : " (was " + n.carrier() + " " + n.service() + ", " + money(n.cost()) + ", " + n.days() + " days)"));
      }
    }
    return deploy(xml, String.join("\n", summary), note, operator, version);
  }

  private Rates deploy(String xml, String summary, String note, String operator, Integer restoredFrom) {
    Decision decision = camunda.newDeployResourceCommand()
        .addResourceStringUtf8(xml, RESOURCE_NAME)
        .send().join()
        .getDecisions().stream()
        .filter(d -> DECISION_ID.equals(d.getDmnDecisionId()))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("The deployment has no decision " + DECISION_ID));
    lastDeployed = new Deployed(decision.getVersion(), decision.getDecisionKey(), xml);
    changes.save(new RateChangeEntity(decision.getDecisionKey(), decision.getVersion(), operator,
        note == null || note.isBlank() ? null : note.trim(), summary, restoredFrom));
    return new Rates(decision.getVersion(), decision.getDecisionKey(), parse(xml));
  }

  private static void requireBase(int baseVersion, Deployed base) {
    if (baseVersion != base.version()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The rates changed meanwhile: version " + base.version()
          + " is the newest, not " + baseVersion + ". Reload and make your change again.");
    }
  }

  /** The newest version: from the search, or the one this app just deployed if the search doesn't show it yet. */
  private Deployed latest() {
    DecisionDefinition found = camunda.newDecisionDefinitionSearchRequest()
        .filter(f -> f.decisionDefinitionId(DECISION_ID))
        .sort(s -> s.version().desc())
        .page(p -> p.limit(1))
        .send().join().items().stream().findFirst().orElse(null);
    Deployed mine = lastDeployed;
    if (mine != null && (found == null || mine.version() >= found.getVersion())) {
      return mine;
    }
    if (found == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "Camunda doesn't have the shipping-carrier decision yet (or its search data hasn't caught up).");
    }
    return new Deployed(found.getVersion(), found.getDecisionKey(),
        camunda.newDecisionRequirementsGetXmlRequest(found.getDecisionRequirementsKey()).send().join());
  }

  static Rule validate(Rule rule, RuleChange change) {
    String carrier = change.carrier() == null ? rule.carrier() : change.carrier().trim();
    String service = change.service() == null ? rule.service() : change.service().trim();
    BigDecimal cost = change.cost() == null ? rule.cost() : change.cost();
    int days = change.days() == null ? rule.days() : change.days();
    if (!LABEL.matcher(carrier).matches() || !LABEL.matcher(service).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          label(rule) + ": carrier and service are 1-30 letters, digits, spaces or & . ' + -");
    }
    if (cost.signum() < 0 || cost.compareTo(MAX_COST) > 0 || cost.stripTrailingZeros().scale() > 2) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label(rule) + ": the cost is 0.00 to 999.99 EUR.");
    }
    if (days < 1 || days > MAX_DAYS) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label(rule) + ": delivery days are 1 to " + MAX_DAYS + ".");
    }
    return new Rule(rule.ruleId(), rule.index(), rule.description(), rule.zone(), rule.size(), rule.express(),
        carrier, service, cost.setScale(2, RoundingMode.UNNECESSARY), days);
  }

  /** The rules of the carrier table, top to bottom. */
  static List<Rule> parse(String xml) {
    Element table = table(document(xml));
    List<Rule> rules = new ArrayList<>();
    NodeList list = table.getElementsByTagNameNS(DMN_NS, "rule");
    for (int i = 0; i < list.getLength(); i++) {
      Element rule = (Element) list.item(i);
      List<Element> in = children(rule, "inputEntry");
      List<Element> out = outputEntries(rule);
      if (in.size() < 3 || out.size() < 4) {
        throw new IllegalStateException("Rule " + rule.getAttribute("id") + " doesn't have 3 inputs and 4 outputs");
      }
      List<Element> description = children(rule, "description");
      rules.add(new Rule(rule.getAttribute("id"), i + 1,
          description.isEmpty() ? null : description.get(0).getTextContent().trim(),
          unquote(textOf(in.get(0))), unquote(textOf(in.get(1))), unquote(textOf(in.get(2))),
          unquote(textOf(out.get(0))), unquote(textOf(out.get(1))),
          new BigDecimal(textOf(out.get(2))).setScale(2, RoundingMode.HALF_UP), Integer.parseInt(textOf(out.get(3)))));
    }
    return rules;
  }

  static Document document(String xml) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      // No DTDs or external entities: the XML comes from Camunda, but parse it safely anyway
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setExpandEntityReferences(false);
      return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException("Could not read the shipping-carrier DMN: " + e.getMessage(), e);
    }
  }

  static String serialize(Document doc) {
    try {
      doc.setXmlStandalone(true);
      var transformer = TransformerFactory.newInstance().newTransformer();
      transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
      StringWriter out = new StringWriter();
      transformer.transform(new DOMSource(doc), new StreamResult(out));
      return out.toString();
    } catch (Exception e) {
      throw new IllegalStateException("Could not write the DMN: " + e.getMessage(), e);
    }
  }

  private static Element table(Document doc) {
    NodeList tables = doc.getElementsByTagNameNS(DMN_NS, "decisionTable");
    for (int i = 0; i < tables.getLength(); i++) {
      Element t = (Element) tables.item(i);
      if (TABLE_ID.equals(t.getAttribute("id"))) {
        return t;
      }
    }
    throw new IllegalStateException("The DMN has no decision table " + TABLE_ID);
  }

  private static Element ruleElement(Document doc, String ruleId) {
    NodeList list = table(doc).getElementsByTagNameNS(DMN_NS, "rule");
    for (int i = 0; i < list.getLength(); i++) {
      if (ruleId.equals(((Element) list.item(i)).getAttribute("id"))) {
        return (Element) list.item(i);
      }
    }
    throw new IllegalStateException("No rule " + ruleId);
  }

  private static List<Element> outputEntries(Element rule) {
    return children(rule, "outputEntry");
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

  private static String textOf(Element entry) {
    List<Element> text = children(entry, "text");
    return text.isEmpty() ? "" : text.get(0).getTextContent().trim();
  }

  private static void text(Element entry, String value) {
    children(entry, "text").get(0).setTextContent(value);
  }

  static String unquote(String s) {
    return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
  }

  private static String quoted(String s) {
    return "\"" + s + "\"";
  }

  private static String money(BigDecimal b) {
    return b.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  /** "Domestic, small, express" for a rule. */
  static String label(Rule r) {
    List<String> parts = new ArrayList<>();
    parts.add("-".equals(r.zone()) ? "any zone" : r.zone().toLowerCase());
    if (!"-".equals(r.size())) parts.add(r.size().toLowerCase());
    if ("true".equals(r.express())) parts.add("express");
    String s = String.join(", ", parts);
    return Character.toUpperCase(s.charAt(0)) + s.substring(1);
  }
}
