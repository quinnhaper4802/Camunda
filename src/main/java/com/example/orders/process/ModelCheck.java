package com.example.orders.process;

import io.camunda.client.annotation.JobWorker;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Reads the app's BPMN and DMN files and lists what would break or confuse at run time: a job type
 * without a worker, a message without a correlation key, a gateway flow without a condition, a called
 * decision or process that isn't there, a step nothing leads to. Camunda checks part of this when it
 * deploys; the rest only shows as an incident or a stuck instance.
 */
@Service
public class ModelCheck {

  public static final String ERROR = "ERROR";
  public static final String WARNING = "WARNING";
  public static final String INFO = "INFO";
  static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
  static final String ZEEBE = "http://camunda.org/schema/zeebe/1.0";
  static final String DMN = "https://www.omg.org/spec/DMN/20191111/MODEL/";
  private static final Set<String> FLOW_NODES = Set.of("task", "serviceTask", "sendTask", "receiveTask", "userTask",
      "manualTask", "businessRuleTask", "scriptTask", "callActivity", "subProcess", "adHocSubProcess", "transaction",
      "startEvent", "endEvent", "intermediateCatchEvent", "intermediateThrowEvent", "boundaryEvent",
      "exclusiveGateway", "inclusiveGateway", "parallelGateway", "eventBasedGateway", "complexGateway");
  private static final Set<String> NAMED = Set.of("task", "serviceTask", "sendTask", "receiveTask", "userTask",
      "manualTask", "businessRuleTask", "scriptTask", "callActivity", "subProcess", "adHocSubProcess",
      "intermediateCatchEvent", "intermediateThrowEvent", "boundaryEvent");

  /** rule: a short name such as NO_WORKER; elementId null for findings about a whole file or worker. */
  public record Finding(String severity, String rule, String file, String processId, String elementId,
      String elementName, String message) {}

  public record Report(List<String> files, int processes, int decisions, int workers, Map<String, Long> counts,
      List<Finding> findings) {}

  private final Report report;

  public ModelCheck() throws IOException {
    var resolver = new PathMatchingResourcePatternResolver();
    this.report = check(List.of(resolver.getResources("classpath*:camunda/*.bpmn")),
        List.of(resolver.getResources("classpath*:camunda/*.dmn")), workerTypes("com.example.orders"));
  }

  /** The files can't change while the app runs, so they are checked once. */
  public Report report() {
    return report;
  }

  /** The job types this app's @JobWorker methods serve (an empty type means the method's name). */
  public static Set<String> workerTypes(String basePackage) {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
    Set<String> types = new TreeSet<>();
    for (var candidate : scanner.findCandidateComponents(basePackage)) {
      try {
        for (Method m : Class.forName(candidate.getBeanClassName()).getDeclaredMethods()) {
          JobWorker w = m.getAnnotation(JobWorker.class);
          if (w != null) {
            types.add(w.type().isEmpty() ? m.getName() : w.type());
          }
        }
      } catch (ClassNotFoundException e) {
        throw new IllegalStateException(e);
      }
    }
    return types;
  }

  public static Report check(List<Resource> bpmnFiles, List<Resource> dmnFiles, Set<String> workers) throws IOException {
    Map<String, Document> bpmn = new LinkedHashMap<>();
    for (Resource r : bpmnFiles) {
      bpmn.put(r.getFilename(), parse(r.getInputStream()));
    }
    Map<String, String> decisions = new LinkedHashMap<>(); // decision id -> file
    Set<String> required = new HashSet<>(); // decisions another decision needs (a DRD): called through it
    for (Resource r : dmnFiles) {
      Document d = parse(r.getInputStream());
      for (Element e : all(d.getDocumentElement(), DMN, "decision")) {
        decisions.put(e.getAttribute("id"), r.getFilename());
      }
      all(d.getDocumentElement(), DMN, "requiredDecision").forEach(e -> required.add(e.getAttribute("href").replaceFirst("^#", "")));
    }
    return check(bpmn, decisions, required, workers);
  }

  /** For tests: BPMN as text. */
  static Report check(Map<String, String> bpmnXml, Set<String> decisions, Set<String> workers) {
    Map<String, Document> bpmn = new LinkedHashMap<>();
    bpmnXml.forEach((file, xml) -> bpmn.put(file, parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))));
    Map<String, String> d = new LinkedHashMap<>();
    decisions.forEach(id -> d.put(id, "test.dmn"));
    return check(bpmn, d, Set.of(), workers);
  }

  private static Report check(Map<String, Document> bpmn, Map<String, String> decisions, Set<String> required,
      Set<String> workers) {
    List<Finding> findings = new ArrayList<>();
    Set<String> processIds = new HashSet<>();
    bpmn.values().forEach(d -> all(d.getDocumentElement(), BPMN, "process").forEach(p -> processIds.add(p.getAttribute("id"))));
    Set<String> usedTypes = new HashSet<>();
    Set<String> calledDecisions = new HashSet<>();
    int processes = 0;

    for (var file : bpmn.entrySet()) {
      Element root = file.getValue().getDocumentElement();
      Map<String, Element> messages = new HashMap<>();
      all(root, BPMN, "message").forEach(m -> messages.put(m.getAttribute("id"), m));
      for (Element process : all(root, BPMN, "process")) {
        processes++;
        String pid = process.getAttribute("id");
        var at = new Object() {
          void add(String severity, String rule, Element e, String message) {
            findings.add(new Finding(severity, rule, file.getKey(), pid, e == null ? null : e.getAttribute("id"),
                e == null || e.getAttribute("name").isBlank() ? null : e.getAttribute("name"), message));
          }
        };
        Map<String, Element> flows = new HashMap<>();
        all(process, BPMN, "sequenceFlow").forEach(f -> flows.put(f.getAttribute("id"), f));
        Map<String, List<Element>> incoming = new HashMap<>(), outgoing = new HashMap<>();
        for (Element f : flows.values()) {
          outgoing.computeIfAbsent(f.getAttribute("sourceRef"), k -> new ArrayList<>()).add(f);
          incoming.computeIfAbsent(f.getAttribute("targetRef"), k -> new ArrayList<>()).add(f);
        }

        for (Element e : descendants(process)) {
          String kind = e.getLocalName();
          if (!BPMN.equals(e.getNamespaceURI()) || !FLOW_NODES.contains(kind)) {
            continue;
          }
          String id = e.getAttribute("id");
          Element parent = (Element) e.getParentNode();
          boolean inAdHoc = "adHocSubProcess".equals(parent.getLocalName());
          boolean eventSubProcess = "true".equals(e.getAttribute("triggeredByEvent"));
          boolean compensation = "true".equals(e.getAttribute("isForCompensation"))
              || ("boundaryEvent".equals(kind) && child(e, BPMN, "compensateEventDefinition") != null);
          boolean link = child(e, BPMN, "linkEventDefinition") != null;
          int in = incoming.getOrDefault(id, List.of()).size();
          List<Element> out = outgoing.getOrDefault(id, List.of());

          // Job types: tasks, message throw/end events, and listeners
          for (Element def : all(e, ZEEBE, "taskDefinition")) {
            if (def.getParentNode().getParentNode() == e) {
              usedTypes.add(def.getAttribute("type"));
              checkType(def.getAttribute("type"), workers, e, at::add, "the step");
            }
          }
          for (Element listener : all(e, ZEEBE, "executionListener")) {
            if (closest(listener, BPMN) == e) {
              usedTypes.add(listener.getAttribute("type"));
              checkType(listener.getAttribute("type"), workers, e, at::add, "its execution listener");
            }
          }
          for (Element listener : all(e, ZEEBE, "taskListener")) {
            if (closest(listener, BPMN) == e) {
              usedTypes.add(listener.getAttribute("type"));
              checkType(listener.getAttribute("type"), workers, e, at::add, "its task listener");
            }
          }

          // Flows in and out
          if (in == 0 && !inAdHoc && !eventSubProcess && !compensation && !link
              && !Set.of("startEvent", "boundaryEvent").contains(kind)) {
            at.add(ERROR, "UNREACHABLE", e, "Nothing leads to this step: no flow comes in, so it never runs.");
          }
          if (out.isEmpty() && !inAdHoc && !compensation && !eventSubProcess && !"endEvent".equals(kind)
              && !(link && "intermediateThrowEvent".equals(kind))) {
            at.add("boundaryEvent".equals(kind) ? ERROR : WARNING, "boundaryEvent".equals(kind) ? "DEAD_END" : "IMPLICIT_END", e,
                "boundaryEvent".equals(kind) ? "No flow goes out: when this event happens, the path just ends."
                    : "No flow goes out, so the path ends here without an end event. Camunda allows it; an end event says it on purpose.");
          }

          // Gateways
          if (Set.of("exclusiveGateway", "inclusiveGateway").contains(kind) && out.size() > 1) {
            String dflt = e.getAttribute("default");
            for (Element f : out) {
              if (!f.getAttribute("id").equals(dflt) && child(f, BPMN, "conditionExpression") == null) {
                at.add(ERROR, "FLOW_WITHOUT_CONDITION", e, "The way to \"" + name(process, f.getAttribute("targetRef"))
                    + "\" has no condition and isn't the default: Camunda refuses to deploy it.");
              }
            }
            if (dflt.isEmpty() && "exclusiveGateway".equals(kind)) {
              at.add(WARNING, "NO_DEFAULT_FLOW", e, "No default flow: if no condition is true, the instance stops with an incident.");
            }
          }

          // Messages
          for (Element def : all(e, BPMN, "messageEventDefinition")) {
            if (def.getParentNode() == e) {
              checkMessage(def.getAttribute("messageRef"), kind, e, messages, at::add);
            }
          }
          if ("receiveTask".equals(kind)) {
            checkMessage(e.getAttribute("messageRef"), kind, e, messages, at::add);
          }

          // What a step calls
          Element called = child(child(e, BPMN, "extensionElements"), ZEEBE, "calledDecision");
          if (called != null) {
            String decision = called.getAttribute("decisionId");
            calledDecisions.add(decision);
            if (!decision.startsWith("=") && !decisions.containsKey(decision)) {
              at.add(ERROR, "UNKNOWN_DECISION", e, "Calls decision \"" + decision + "\", which no DMN file of the app has.");
            }
          }
          Element calledProcess = child(child(e, BPMN, "extensionElements"), ZEEBE, "calledElement");
          if (calledProcess != null) {
            String target = calledProcess.getAttribute("processId");
            if (!target.startsWith("=") && !processIds.contains(target)) {
              at.add(ERROR, "UNKNOWN_PROCESS", e, "Calls process \"" + target + "\", which no BPMN file of the app has.");
            }
          }

          if (NAMED.contains(kind) && e.getAttribute("name").isBlank() && !compensation) {
            at.add(INFO, "NO_NAME", e, "Has no name: Operate, Tasklist and this dashboard can only show its id.");
          }
        }
      }
    }

    for (String type : workers) {
      if (!usedTypes.contains(type)) {
        findings.add(new Finding(WARNING, "UNUSED_WORKER", null, null, null, null,
            "The app has a job worker for \"" + type + "\", but no BPMN file uses that job type: it polls for nothing."));
      }
    }
    decisions.forEach((id, file) -> {
      if (!calledDecisions.contains(id) && !required.contains(id)) {
        findings.add(new Finding(INFO, "DECISION_NOT_CALLED", file, null, id, null,
            "No process calls decision \"" + id + "\". The app may evaluate it itself; otherwise it's unused."));
      }
    });

    findings.sort(Comparator.comparing((Finding f) -> List.of(ERROR, WARNING, INFO).indexOf(f.severity()))
        .thenComparing(f -> f.file() == null ? "~" : f.file()).thenComparing(Finding::rule));
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String s : List.of(ERROR, WARNING, INFO)) {
      counts.put(s, findings.stream().filter(f -> f.severity().equals(s)).count());
    }
    return new Report(List.copyOf(bpmn.keySet()), processes, decisions.size(), workers.size(), counts, List.copyOf(findings));
  }

  private interface Add {
    void add(String severity, String rule, Element e, String message);
  }

  private static void checkType(String type, Set<String> workers, Element e, Add add, String what) {
    if (type.isBlank()) {
      add.add(ERROR, "NO_JOB_TYPE", e, "The job type of " + what + " is empty.");
    } else if (!type.startsWith("=") && !type.startsWith("io.camunda") && !workers.contains(type)) {
      add.add(ERROR, "NO_WORKER", e, "No job worker in the app takes job type \"" + type + "\" (" + what
          + "): its jobs wait until they time out, then an incident.");
    }
  }

  private static void checkMessage(String ref, String kind, Element e, Map<String, Element> messages, Add add) {
    Element message = messages.get(ref);
    if (message == null) {
      add.add(ERROR, "UNKNOWN_MESSAGE", e, "Waits for a message that isn't defined (messageRef \"" + ref + "\").");
      return;
    }
    boolean receives = !Set.of("intermediateThrowEvent", "endEvent").contains(kind);
    boolean processStart = "startEvent".equals(kind) && !"subProcess".equals(e.getParentNode().getLocalName());
    Element subscription = child(child(message, BPMN, "extensionElements"), ZEEBE, "subscription");
    if (receives && !processStart && (subscription == null || subscription.getAttribute("correlationKey").isBlank())) {
      add.add(ERROR, "NO_CORRELATION_KEY", e, "Message \"" + message.getAttribute("name")
          + "\" has no correlation key: Camunda can't tell which instance it is for.");
    }
  }

  private static String name(Element process, String id) {
    for (Element e : descendants(process)) {
      if (id.equals(e.getAttribute("id"))) {
        return e.getAttribute("name").isBlank() ? id : e.getAttribute("name");
      }
    }
    return id;
  }

  /** The nearest BPMN element above a Zeebe extension. */
  private static Element closest(Element e, String ns) {
    Node n = e.getParentNode();
    while (n instanceof Element el && !(ns.equals(el.getNamespaceURI()) && !"extensionElements".equals(el.getLocalName()))) {
      n = n.getParentNode();
    }
    return (Element) n;
  }

  private static Element child(Element parent, String ns, String name) {
    if (parent == null) {
      return null;
    }
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && ns.equals(e.getNamespaceURI()) && name.equals(e.getLocalName())) {
        return e;
      }
    }
    return null;
  }

  private static List<Element> all(Element root, String ns, String name) {
    NodeList list = root.getElementsByTagNameNS(ns, name);
    List<Element> result = new ArrayList<>(list.getLength());
    for (int i = 0; i < list.getLength(); i++) {
      result.add((Element) list.item(i));
    }
    return result;
  }

  private static List<Element> descendants(Element root) {
    NodeList list = root.getElementsByTagNameNS(BPMN, "*");
    List<Element> result = new ArrayList<>(list.getLength());
    for (int i = 0; i < list.getLength(); i++) {
      result.add((Element) list.item(i));
    }
    return result;
  }

  private static Document parse(InputStream in) {
    try (in) {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      return factory.newDocumentBuilder().parse(in);
    } catch (Exception e) {
      throw new IllegalStateException("Can't read the model: " + e.getMessage(), e);
    }
  }
}
