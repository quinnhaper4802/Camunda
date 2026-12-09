package com.example.orders.process;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Builds the mapping instructions of a process instance migration from the BPMN XML of two
 * versions: every flow node that kept its id and its type in the new version is mapped to
 * itself. Camunda then checks the plan against each instance and rejects the migration if an
 * active element has no mapping or would change its type.
 */
public final class MigrationPlanner {

  private static final String BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL";

  /** BPMN elements that can be active in a process instance (the ones a migration maps). */
  static final Set<String> FLOW_NODES = Set.of(
      "task", "serviceTask", "userTask", "sendTask", "receiveTask", "scriptTask", "businessRuleTask",
      "manualTask", "callActivity", "subProcess", "adHocSubProcess", "transaction",
      "startEvent", "endEvent", "intermediateCatchEvent", "intermediateThrowEvent", "boundaryEvent",
      "exclusiveGateway", "parallelGateway", "inclusiveGateway", "eventBasedGateway");

  private static final Pattern DETAIL = Pattern.compile("detail: ([^\\n]*)");
  private static final Pattern REJECTED = Pattern.compile("^Command '\\w+' rejected with code '\\w+': ");
  private static final Pattern MIGRATE = Pattern.compile("^Expected to migrate process instance '\\d+' but ");

  private MigrationPlanner() {}

  /** The flow nodes of a BPMN document: element id to element type (e.g. "userTask"). */
  public static Map<String, String> flowNodes(String bpmnXml) {
    return read(bpmnXml, false);
  }

  /** The names of the flow nodes that have one: element id to name (e.g. "Ship order"). */
  public static Map<String, String> names(String bpmnXml) {
    return read(bpmnXml, true);
  }

  private static Map<String, String> read(String bpmnXml, boolean names) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      NodeList all = factory.newDocumentBuilder()
          .parse(new ByteArrayInputStream(bpmnXml.getBytes(StandardCharsets.UTF_8)))
          .getElementsByTagNameNS(BPMN_NS, "*");
      Map<String, String> nodes = new LinkedHashMap<>();
      for (int i = 0; i < all.getLength(); i++) {
        Element element = (Element) all.item(i);
        String id = element.getAttribute("id");
        if (FLOW_NODES.contains(element.getLocalName()) && !id.isEmpty()) {
          String name = element.getAttribute("name").replaceAll("\\s+", " ").trim();
          if (!names) {
            nodes.put(id, element.getLocalName());
          } else if (!name.isEmpty()) {
            nodes.put(id, name);
          }
        }
      }
      return nodes;
    } catch (Exception e) {
      throw new IllegalArgumentException("Not a readable BPMN document: " + e.getMessage(), e);
    }
  }

  /** The ids to map: in both versions, with the same type. */
  public static List<String> sameElements(Map<String, String> source, Map<String, String> target) {
    return source.entrySet().stream()
        .filter(e -> e.getValue().equals(target.get(e.getKey())))
        .map(Map.Entry::getKey)
        .toList();
  }

  /** The ids of the old version that the new version no longer has. */
  public static List<String> removed(Map<String, String> source, Map<String, String> target) {
    return source.keySet().stream().filter(id -> !target.containsKey(id)).toList();
  }

  /** Camunda's reason for refusing a command, without the technical wrapping. */
  public static String reason(String message) {
    if (message == null) {
      return "Camunda refused the command.";
    }
    Matcher m = DETAIL.matcher(message);
    String detail = m.find() ? m.group(1).trim() : message.trim();
    if (detail.endsWith("'")) {
      detail = detail.substring(0, detail.length() - 1);
    }
    detail = REJECTED.matcher(detail).replaceFirst("");
    // "Expected to migrate process instance '123' but no mapping..." -> "No mapping..." (same text for every instance)
    Matcher migrate = MIGRATE.matcher(detail);
    if (migrate.find()) {
      String rest = detail.substring(migrate.end());
      detail = rest.isEmpty() ? rest : Character.toUpperCase(rest.charAt(0)) + rest.substring(1);
    }
    return detail;
  }
}
