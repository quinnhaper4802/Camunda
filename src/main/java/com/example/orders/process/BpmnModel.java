package com.example.orders.process;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The parts of a BPMN document that decide how a process behaves, per element: its type, name,
 * where it sits, and its Camunda settings (job type, called process, decision, timer, message,
 * mappings, headers, listeners, multi-instance, conditions), in a form two versions can be compared in.
 */
public final class BpmnModel {

  static final String BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL";
  static final String ZEEBE_NS = "http://camunda.org/schema/zeebe/1.0";

  /** Readable names for Camunda's extension elements. */
  static final Map<String, String> LABELS = Map.ofEntries(
      Map.entry("taskDefinition", "job type"), Map.entry("input", "input mapping"),
      Map.entry("output", "output mapping"), Map.entry("header", "header"),
      Map.entry("calledElement", "called process"), Map.entry("calledDecision", "decision"),
      Map.entry("formDefinition", "form"), Map.entry("assignmentDefinition", "assignment"),
      Map.entry("taskSchedule", "due date"), Map.entry("priorityDefinition", "priority"),
      Map.entry("loopCharacteristics", "multi-instance"), Map.entry("subscription", "correlation key"),
      Map.entry("script", "script"), Map.entry("executionListener", "execution listener"),
      Map.entry("taskListener", "task listener"), Map.entry("userTask", "Camunda user task"),
      Map.entry("adHoc", "ad-hoc"), Map.entry("properties", "properties"), Map.entry("property", "property"),
      Map.entry("linkedResource", "linked resource"), Map.entry("versionTag", "version tag"));

  public record El(String id, String type, String name, String parent, Map<String, String> details) {}

  public record Flow(String id, String source, String target, String condition, String parent) {}

  private final Map<String, El> elements;
  private final Map<String, Flow> flows;
  private final Map<String, String> flowNames;
  private final Map<String, String> documentation;
  private final Map<String, String> associations;

  private BpmnModel(Map<String, El> elements, Map<String, Flow> flows, Map<String, String> flowNames,
      Map<String, String> documentation, Map<String, String> associations) {
    this.elements = elements;
    this.flows = flows;
    this.flowNames = flowNames;
    this.documentation = documentation;
    this.associations = associations;
  }

  public Map<String, El> elements() {
    return elements;
  }

  public Map<String, Flow> flows() {
    return flows;
  }

  /** What is written on a sequence flow, e.g. "Yes" (only flows that have a name). */
  public Map<String, String> flowNames() {
    return flowNames;
  }

  /** The documentation texts, by element id (a process has its own). */
  public Map<String, String> documentation() {
    return documentation;
  }

  /** Source to target of the associations: from an "undo" boundary event to the step that undoes. */
  public Map<String, String> associations() {
    return associations;
  }

  public static BpmnModel parse(String xml) {
    Document doc;
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalArgumentException("Not a readable BPMN document: " + e.getMessage(), e);
    }
    Map<String, String> refNames = new HashMap<>();
    for (String kind : List.of("message", "signal", "error", "escalation")) {
      NodeList defs = doc.getElementsByTagNameNS(BPMN_NS, kind);
      for (int i = 0; i < defs.getLength(); i++) {
        Element d = (Element) defs.item(i);
        String label = !d.getAttribute("errorCode").isEmpty() ? d.getAttribute("errorCode")
            : !d.getAttribute("escalationCode").isEmpty() ? d.getAttribute("escalationCode") : d.getAttribute("name");
        refNames.put(d.getAttribute("id"), label);
        // A message's correlation key lives on the message
        Element ext = child(d, BPMN_NS, "extensionElements");
        Element sub = ext == null ? null : child(ext, ZEEBE_NS, "subscription");
        if (sub != null) {
          refNames.put(d.getAttribute("id") + "#key", sub.getAttribute("correlationKey"));
        }
      }
    }
    Map<String, El> elements = new LinkedHashMap<>();
    Map<String, Flow> flows = new LinkedHashMap<>();
    Map<String, String> flowNames = new HashMap<>();
    Map<String, String> documentation = new HashMap<>();
    Map<String, String> associations = new LinkedHashMap<>();
    NodeList all = doc.getElementsByTagNameNS(BPMN_NS, "*");
    for (int i = 0; i < all.getLength(); i++) {
      Element e = (Element) all.item(i);
      String id = e.getAttribute("id");
      if (id.isEmpty()) {
        continue;
      }
      String type = e.getLocalName();
      Element text = child(e, BPMN_NS, "documentation");
      if (text != null && !text.getTextContent().isBlank()) {
        documentation.put(id, clean(text.getTextContent()));
      }
      if ("association".equals(type)) {
        associations.put(e.getAttribute("sourceRef"), e.getAttribute("targetRef"));
      } else if ("sequenceFlow".equals(type)) {
        if (e.hasAttribute("name")) {
          flowNames.put(id, clean(e.getAttribute("name")));
        }
        Element cond = child(e, BPMN_NS, "conditionExpression");
        flows.put(id, new Flow(id, e.getAttribute("sourceRef"), e.getAttribute("targetRef"),
            cond == null ? null : clean(cond.getTextContent()), parentOf(e)));
      } else if (MigrationPlanner.FLOW_NODES.contains(type)) {
        elements.put(id, new El(id, type, clean(e.getAttribute("name")), parentOf(e), details(e, refNames)));
      }
    }
    return new BpmnModel(elements, flows, flowNames, documentation, associations);
  }

  static Map<String, String> details(Element e, Map<String, String> refNames) {
    Map<String, List<String>> collected = new TreeMap<>();
    for (String attr : List.of("attachedToRef", "cancelActivity", "triggeredByEvent", "default", "isInterrupting")) {
      if (e.hasAttribute(attr)) {
        collected.computeIfAbsent(attr, k -> new ArrayList<>()).add(e.getAttribute(attr));
      }
    }
    if (e.hasAttribute("messageRef")) { // a receive task
      collected.computeIfAbsent("message", k -> new ArrayList<>()).add(eventDefinition(e, refNames, false));
    }
    for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!(n instanceof Element c) || !BPMN_NS.equals(c.getNamespaceURI())) {
        continue;
      }
      String name = c.getLocalName();
      if ("extensionElements".equals(name)) {
        zeebe(c, collected);
      } else if (name.endsWith("EventDefinition")) {
        collected.computeIfAbsent(name.replace("EventDefinition", " event"), k -> new ArrayList<>())
            .add(eventDefinition(c, refNames, true));
      } else if ("multiInstanceLoopCharacteristics".equals(name)) {
        collected.computeIfAbsent("multi-instance", k -> new ArrayList<>())
            .add("true".equals(c.getAttribute("isSequential")) ? "sequential" : "parallel");
        Element ext = child(c, BPMN_NS, "extensionElements");
        if (ext != null) {
          zeebe(ext, collected);
        }
        Element completion = child(c, BPMN_NS, "completionCondition");
        if (completion != null) {
          collected.computeIfAbsent("completion condition", k -> new ArrayList<>()).add(clean(completion.getTextContent()));
        }
      }
    }
    Map<String, String> details = new LinkedHashMap<>();
    collected.forEach((k, v) -> details.put(k, String.join("; ", v)));
    return details;
  }

  private static void zeebe(Element extensionElements, Map<String, List<String>> collected) {
    NodeList zs = extensionElements.getElementsByTagNameNS(ZEEBE_NS, "*");
    for (int i = 0; i < zs.getLength(); i++) {
      Element z = (Element) zs.item(i);
      String local = z.getLocalName();
      // Containers only group their children (ioMapping, taskHeaders, executionListeners, ...)
      if (z.getAttributes().getLength() == 0 && hasElementChildren(z)) {
        continue;
      }
      // One entry per mapping, header and property, so a change shows on its own
      String key = switch (local) {
        case "input", "output" -> z.hasAttribute("target") ? LABELS.get(local) + " " + z.getAttribute("target") : null;
        case "header" -> z.hasAttribute("key") ? "header " + z.getAttribute("key") : null;
        case "property" -> z.hasAttribute("name") ? "property " + z.getAttribute("name") : null;
        default -> null;
      };
      if (key != null) {
        String value = z.hasAttribute("source") ? z.getAttribute("source") : z.hasAttribute("value") ? z.getAttribute("value") : "";
        collected.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        continue;
      }
      String text = attributes(z);
      if (text.isEmpty() && !hasElementChildren(z)) {
        text = clean(z.getTextContent());
      }
      collected.computeIfAbsent(LABELS.getOrDefault(local, local), k -> new ArrayList<>()).add(text.isEmpty() ? "yes" : text);
    }
  }

  private static String eventDefinition(Element def, Map<String, String> refNames, boolean withChildren) {
    List<String> parts = new ArrayList<>();
    for (String ref : List.of("messageRef", "signalRef", "errorRef", "escalationRef")) {
      if (def.hasAttribute(ref)) {
        String id = def.getAttribute(ref);
        parts.add(refNames.getOrDefault(id, id));
        if (refNames.containsKey(id + "#key")) {
          parts.add("key " + refNames.get(id + "#key"));
        }
      }
    }
    for (Node n = withChildren ? def.getFirstChild() : null; n != null; n = n.getNextSibling()) {
      if (n instanceof Element c) {
        parts.add(c.getLocalName() + " " + clean(c.getTextContent()));
      }
    }
    return parts.isEmpty() ? "yes" : String.join(", ", parts);
  }

  private static String attributes(Element z) {
    NamedNodeMap attrs = z.getAttributes();
    Map<String, String> sorted = new TreeMap<>();
    for (int i = 0; i < attrs.getLength(); i++) {
      Node a = attrs.item(i);
      if (a.getNodeName().startsWith("xmlns")) {
        continue;
      }
      sorted.put(a.getLocalName() == null ? a.getNodeName() : a.getLocalName(), a.getNodeValue());
    }
    // A mapping reads best as "target = source"
    if (sorted.containsKey("target") && sorted.containsKey("source") && sorted.size() == 2) {
      return sorted.get("target") + " = " + sorted.get("source");
    }
    if (sorted.containsKey("key") && sorted.containsKey("value") && sorted.size() == 2) {
      return sorted.get("key") + " = " + sorted.get("value");
    }
    List<String> parts = new ArrayList<>();
    sorted.forEach((k, v) -> parts.add(k + " " + v));
    return String.join(", ", parts);
  }

  private static boolean hasElementChildren(Element e) {
    for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element) {
        return true;
      }
    }
    return false;
  }

  /** The id of the enclosing sub-process, or null at the top of the process. */
  private static String parentOf(Element e) {
    for (Node p = e.getParentNode(); p instanceof Element pe; p = p.getParentNode()) {
      String local = pe.getLocalName();
      if ("process".equals(local)) {
        return null;
      }
      if (BPMN_NS.equals(pe.getNamespaceURI()) && MigrationPlanner.FLOW_NODES.contains(local)) {
        return pe.getAttribute("id");
      }
    }
    return null;
  }

  private static Element child(Element e, String ns, String local) {
    for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element c && ns.equals(c.getNamespaceURI()) && local.equals(c.getLocalName())) {
        return c;
      }
    }
    return null;
  }

  static String clean(String s) {
    return s == null ? null : s.replaceAll("\\s+", " ").trim();
  }
}
