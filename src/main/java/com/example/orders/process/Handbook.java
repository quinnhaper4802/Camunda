package com.example.orders.process;

import com.example.orders.process.BpmnModel.El;
import com.example.orders.process.BpmnModel.Flow;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A process in words, worked out from its BPMN: every step in the order of the flow, who or what does it,
 * what can interrupt it, where each decision leads and how it is undone. Being made from the deployed
 * model, it can't fall behind the process the way a document somebody wrote does.
 */
public final class Handbook {

  /**
   * {@code text}: what the step does; {@code ways}: where a decision leads; {@code events}: what can happen
   * meanwhile (timers, errors, undo); {@code documentation}: what the modeler wrote; {@code steps}: inside it.
   */
  public record Step(String id, String name, String kind, String text, List<String> ways, List<String> events,
      String documentation, List<Step> steps) {}

  public record Guide(String processId, String name, int version, String documentation, List<Step> steps) {}

  private static final Pattern PART = Pattern.compile("(?:^|, )(\\w+) ");

  private final BpmnModel model;
  private final Map<String, List<Flow>> outgoing;
  private final Map<String, List<El>> attached;

  private Handbook(BpmnModel model) {
    this.model = model;
    this.outgoing = model.flows().values().stream().collect(Collectors.groupingBy(Flow::source));
    this.attached = model.elements().values().stream().filter(e -> e.details().containsKey("attachedToRef"))
        .collect(Collectors.groupingBy(e -> e.details().get("attachedToRef")));
  }

  public static Guide of(String processId, String name, int version, String xml) {
    BpmnModel model = BpmnModel.parse(xml);
    return new Guide(processId, name == null || name.isBlank() ? processId : name, version,
        model.documentation().get(processId), new Handbook(model).steps(null));
  }

  private List<Step> steps(String parent) {
    Set<String> undo = new HashSet<>(model.associations().values());
    List<El> here = model.elements().values().stream().filter(e -> Objects.equals(e.parent(), parent)).toList();
    List<El> told = inOrder(here).stream()
        // Boundary events and the steps that undo are told with the step they belong to; a nameless gateway only joins
        .filter(e -> !"boundaryEvent".equals(e.type()) && !undo.contains(e.id()) && !joins(e)).toList();
    List<Step> steps = new ArrayList<>();
    for (int i = 0; i < told.size(); i++) {
      El e = told.get(i);
      steps.add(new Step(e.id(), name(e), kind(e), text(e), ways(e, i + 1 < told.size() ? told.get(i + 1) : null), events(e),
          model.documentation().get(e.id()), steps(e.id())));
    }
    return steps;
  }

  private boolean joins(El e) {
    return e.type().endsWith("Gateway") && e.name().isEmpty() && outgoing.getOrDefault(e.id(), List.of()).size() < 2;
  }

  /** The order of the flow: a step comes after everything that leads to it (loops aside); event sub-processes last. */
  private List<El> inOrder(List<El> here) {
    Map<String, El> byId = new HashMap<>();
    here.forEach(e -> byId.put(e.id(), e));
    Set<String> reached = new HashSet<>();
    for (El e : here) {
      next(e).forEach(reached::add);
    }
    List<El> roots = new ArrayList<>(here.stream().filter(e -> !reached.contains(e.id())).toList());
    roots.sort(java.util.Comparator.comparing((El e) -> e.details().containsKey("triggeredByEvent")));
    roots.addAll(here); // a loop nothing leads into has no root
    List<El> done = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (El root : roots) {
      List<El> from = new ArrayList<>();
      visit(root, byId, seen, from);
      Collections.reverse(from);
      done.addAll(from);
    }
    return done;
  }

  /** Depth first without recursion (a model can be long), adding a step when all it leads to is done. */
  private void visit(El root, Map<String, El> byId, Set<String> seen, List<El> out) {
    if (!seen.add(root.id())) {
      return;
    }
    Deque<Object[]> stack = new ArrayDeque<>();
    stack.push(new Object[] {root, new ArrayDeque<>(next(root))});
    while (!stack.isEmpty()) {
      @SuppressWarnings("unchecked")
      Deque<String> todo = (Deque<String>) stack.peek()[1];
      String id = todo.pollLast(); // backwards, as the result is turned around
      if (id == null) {
        out.add((El) stack.pop()[0]);
      } else if (byId.containsKey(id) && seen.add(id)) {
        stack.push(new Object[] {byId.get(id), new ArrayDeque<>(next(byId.get(id)))});
      }
    }
  }

  private Collection<String> next(El e) {
    List<String> next = new ArrayList<>();
    outgoing.getOrDefault(e.id(), List.of()).forEach(f -> next.add(f.target()));
    attached.getOrDefault(e.id(), List.of()).forEach(b -> next.add(b.id()));
    return next;
  }

  private static String name(El e) {
    return e.name() == null || e.name().isEmpty() ? kind(e) : e.name();
  }

  static String kind(El e) {
    return switch (e.type()) {
      case "serviceTask", "sendTask" -> "Automatic step";
      case "userTask", "manualTask" -> "Task for a person";
      case "businessRuleTask" -> "Decision table";
      case "scriptTask" -> "Calculation";
      case "receiveTask", "intermediateCatchEvent" -> "Wait";
      case "callActivity" -> "Other process";
      case "adHocSubProcess" -> "Free choice of steps";
      case "subProcess", "transaction" -> "true".equals(e.details().get("triggeredByEvent")) ? "When something happens" : "Group of steps";
      case "startEvent" -> "Start";
      case "endEvent" -> "End";
      case "intermediateThrowEvent" -> e.details().containsKey("compensate event") ? "Undo" : "Event";
      default -> e.type().endsWith("Gateway") ? "Choice" : "Step";
    };
  }

  private String text(El e) {
    Map<String, String> d = e.details();
    String text = switch (e.type()) {
      case "serviceTask", "sendTask" -> work(d);
      case "userTask" -> person(d);
      case "businessRuleTask" -> d.containsKey("decision")
          ? "The decision " + code(part(d.get("decision"), "decisionId")) + " answers; the result goes to " + code(part(d.get("decision"), "resultVariable")) + "."
          : work(d);
      case "scriptTask" -> d.containsKey("script") ? "Camunda works out " + code(part(d.get("script"), "resultVariable")) + " with an expression." : work(d);
      case "receiveTask" -> "Waits for the message " + message(d.get("message")) + ".";
      case "intermediateCatchEvent" -> "Waits " + trigger(d, true) + ".";
      case "callActivity" -> "Runs the process " + code(part(d.get("called process"), "processId")) + " and waits for it.";
      case "adHocSubProcess" -> "The steps inside run as needed, in any order, until it is complete.";
      case "subProcess", "transaction" -> "true".equals(d.get("triggeredByEvent")) ? started(e.id()) : "The steps inside belong together.";
      case "startEvent" -> has(d, "event") ? "Starts " + trigger(d, false) + "."
          : d.containsKey("property inbound.type") ? "Started by the app, or by a webhook." : e.parent() == null ? "Started by the app or by another process." : "";
      case "endEvent" -> d.containsKey("error event") ? "Raises the error " + code(d.get("error event")) + "."
          : d.containsKey("escalation event") ? "Escalates " + code(d.get("escalation event")) + "."
          : d.containsKey("terminate event") ? "Ends at once, and stops everything else " + (e.parent() == null ? "in the process." : "in the group.")
          : d.containsKey("job type") ? work(d) : "";
      case "intermediateThrowEvent" -> d.containsKey("compensate event") ? "Undoes the steps that were already completed, where they say how."
          : d.containsKey("escalation event") ? "Escalates " + code(d.get("escalation event")) + " and goes on."
          : d.containsKey("signal event") ? "Tells every process that listens for " + code(d.get("signal event")) + "."
          : d.containsKey("job type") ? work(d) : "";
      case "exclusiveGateway" -> "One way is taken.";
      case "inclusiveGateway" -> outgoing.getOrDefault(e.id(), List.of()).size() > 1 ? "Every way that applies is taken, at the same time." : "Waits for the ways that were taken.";
      case "parallelGateway" -> outgoing.getOrDefault(e.id(), List.of()).size() > 1 ? "All ways are taken at the same time." : "Waits for all ways.";
      case "eventBasedGateway" -> "Whatever happens first decides.";
      default -> "";
    };
    String multi = d.get("multi-instance");
    if (multi != null) {
      String of = part(multi.replace("; ", ", "), "inputCollection");
      text += " Runs once for each of " + code(of.replaceFirst("^=", "")) + ", "
          + (multi.startsWith("sequential") ? "one after the other." : "at the same time.");
    }
    return text.trim();
  }

  private static boolean has(Map<String, String> d, String suffix) {
    return d.keySet().stream().anyMatch(k -> k.endsWith(" " + suffix));
  }

  private static String work(Map<String, String> d) {
    String job = d.get("job type");
    if (job == null) {
      return d.containsKey("script") ? "Camunda works it out." : "";
    }
    String type = part(job, "type");
    String retries = part(job, "retries");
    String text = type.startsWith("io.camunda") ? "The connector " + code(type) + " does this" : "The app does this (job " + code(type) + ")";
    if (d.containsKey("header template")) {
      text += " with the message template " + code(d.get("header template"));
    }
    return text + (retries.matches("[2-9]|\\d\\d+") ? ", in up to " + retries + " attempts." : ".");
  }

  private static String person(Map<String, String> d) {
    StringBuilder text = new StringBuilder("A person does this in Tasklist or in the dashboard");
    String who = d.get("assignment");
    if (who != null) {
      String groups = part(who, "candidateGroups");
      String assignee = part(who, "assignee");
      text.append(groups.isEmpty() ? "" : "; offered to " + code(groups)).append(assignee.isEmpty() ? "" : "; assigned to " + code(assignee));
    }
    if (d.containsKey("form")) {
      text.append("; form ").append(code(part(d.get("form"), "formId")));
    }
    if (d.containsKey("due date")) {
      text.append("; with a due date");
    }
    return text.append(".").toString();
  }

  /** "for the message X", "for 2 days": what an event waits for or starts with. */
  private static String trigger(Map<String, String> d, boolean waits) {
    if (d.containsKey("message event")) {
      return (waits ? "for" : "with") + " the message " + message(d.get("message event"));
    }
    if (d.containsKey("timer event")) {
      return timer(d.get("timer event"), waits);
    }
    if (d.containsKey("signal event")) {
      return (waits ? "for" : "with") + " the signal " + code(d.get("signal event"));
    }
    if (d.containsKey("error event")) {
      return "when the error " + code(d.get("error event")) + " is raised";
    }
    if (d.containsKey("escalation event")) {
      return "when " + code(d.get("escalation event")) + " is escalated";
    }
    return d.containsKey("conditional event") ? "when its condition is true" : "when its event happens";
  }

  private static String timer(String definition, boolean waits) {
    String value = definition.replaceFirst("^time\\w+ ", "");
    return definition.startsWith("timeDate") ? "until " + code(value)
        : definition.startsWith("timeCycle") ? "again and again: " + code(value) : (waits ? "for " : "after ") + code(value);
  }

  private static String message(String definition) {
    int key = definition == null ? -1 : definition.indexOf(", key ");
    return key < 0 ? code(definition) : code(definition.substring(0, key)) + " (found by " + code(definition.substring(key + 6).replaceFirst("^=", "")) + ")";
  }

  /** How an event sub-process begins, and whether it stops the process. */
  private String started(String id) {
    return model.elements().values().stream().filter(e -> id.equals(e.parent()) && "startEvent".equals(e.type())).findFirst()
        .map(s -> "Starts " + trigger(s.details(), false) + ("false".equals(s.details().get("isInterrupting"))
            ? "; the process goes on meanwhile." : " and stops what the process was doing.")).orElse("");
  }

  /** Where a choice leads: "Yes: Charge card (if `cardAmount > 0`)", and where a step does that isn't followed by the one told next. */
  private List<String> ways(El e, El toldNext) {
    List<Flow> out = outgoing.getOrDefault(e.id(), List.of());
    if (out.size() == 1) {
      El next = resolve(out.get(0).target());
      return next == null || next.equals(toldNext) ? List.of() : List.of("Goes on with: " + name(next));
    }
    if (!e.type().endsWith("Gateway") || out.size() < 2) {
      return List.of();
    }
    return out.stream().map(f -> {
      String label = model.flowNames().getOrDefault(f.id(), "");
      String condition = f.condition() != null ? " (if " + code(f.condition().replaceFirst("^=\\s*", "")) + ")"
          : f.id().equals(e.details().get("default")) ? " (otherwise)" : "";
      return (label.isEmpty() ? "" : label + ": ") + target(f.target()) + condition;
    }).toList();
  }

  /** The step a flow leads to, through joining gateways without a name. */
  private String target(String id) {
    El e = resolve(id);
    return e == null ? id : name(e);
  }

  private El resolve(String id) {
    Set<String> seen = new HashSet<>();
    El e = model.elements().get(id);
    while (e != null && joins(e) && seen.add(e.id()) && !outgoing.getOrDefault(e.id(), List.of()).isEmpty()) {
      e = model.elements().get(outgoing.get(e.id()).get(0).target());
    }
    return e;
  }

  private List<String> events(El host) {
    return attached.getOrDefault(host.id(), List.of()).stream().map(b -> {
      if (b.details().containsKey("compensate event")) {
        El undo = model.elements().get(model.associations().get(b.id()));
        return undo == null ? "Can be undone." : "Undone by \"" + name(undo) + "\". " + text(undo);
      }
      List<Flow> out = outgoing.getOrDefault(b.id(), List.of());
      String when = trigger(b.details(), false);
      return name(b) + ", " + when + (out.isEmpty() ? "" : ": " + target(out.get(0).target()))
          + ("false".equals(b.details().get("cancelActivity")) ? " (the step goes on)" : "");
    }).toList();
  }

  /** One attribute of "retries 3, type reserve-stock"; values may hold commas and spaces themselves. */
  static String part(String text, String name) {
    if (text == null) {
      return "";
    }
    Matcher m = PART.matcher(text);
    int from = -1;
    while (m.find()) {
      if (from >= 0) {
        return text.substring(from, m.start());
      }
      if (m.group(1).equals(name)) {
        from = m.end();
      }
    }
    return from < 0 ? "" : text.substring(from);
  }

  private static String code(String value) {
    return "`" + (value == null ? "?" : value.replace('`', '\'')) + "`";
  }

  /** The guides as one Markdown document. */
  public static String markdown(List<Guide> guides) {
    StringBuilder b = new StringBuilder();
    if (guides.size() > 1) {
      b.append("# Process handbook\n\nMade from the processes deployed in Camunda.\n\n");
      guides.forEach(g -> b.append("- ").append(escape(g.name())).append(" (`").append(g.processId()).append("`, version ").append(g.version()).append(")\n"));
      b.append('\n');
    }
    for (Guide g : guides) {
      b.append(guides.size() > 1 ? "## " : "# ").append(escape(g.name())).append("\n\n`").append(g.processId()).append("`, version ")
          .append(g.version()).append("\n\n");
      if (g.documentation() != null) {
        b.append(escape(g.documentation())).append("\n\n");
      }
      list(b, g.steps(), "");
      b.append('\n');
    }
    return b.toString();
  }

  private static void list(StringBuilder b, List<Step> steps, String indent) {
    int n = 1;
    for (Step s : steps) {
      String number = n++ + ". ";
      String inner = indent + " ".repeat(number.length());
      b.append(indent).append(number).append("**").append(escape(s.name())).append("** (").append(s.kind().toLowerCase()).append(")");
      b.append(s.text().isEmpty() ? "" : ": " + escape(s.text())).append('\n');
      if (s.documentation() != null) {
        b.append('\n').append(inner).append("> ").append(escape(s.documentation())).append("\n\n");
      }
      s.ways().forEach(w -> b.append(inner).append("- ").append(escape(w)).append('\n'));
      s.events().forEach(e -> b.append(inner).append("- ").append(escape(e)).append('\n'));
      list(b, s.steps(), inner);
    }
  }

  /** Text as text, also when it has Markdown or HTML characters; what is in backticks stays as it is. */
  static String escape(String text) {
    StringBuilder b = new StringBuilder();
    boolean code = false;
    for (char c : text.replaceAll("\\s+", " ").toCharArray()) {
      if (c == '`') {
        code = !code;
      } else if (!code && "\\*_<>[]#|".indexOf(c) >= 0) {
        b.append('\\');
      }
      b.append(c);
    }
    return b.toString();
  }
}
