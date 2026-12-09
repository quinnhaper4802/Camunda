package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * The timers that are waiting in the running instances and when they fire. Camunda has no timer
 * search, so they are worked out the way Camunda creates them: the timer events of each process
 * version's BPMN, the element each waits on (the catch event itself, the activity a boundary event
 * is attached to), when that element became active, and the timer's expression evaluated with the
 * instance's variables.
 */
@Service
public class TimerSchedule {

  static final Duration CACHE = Duration.ofSeconds(10);
  static final Duration LATE = Duration.ofSeconds(30);
  static final int PAGE = 1000;
  static final List<String> SUBJECT_VARIABLES = List.of("orderId", "returnId", "subscriptionId", "caseId", "sku");
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final Pattern REPEAT = Pattern.compile("R(\\d*)/(.+)");

  public enum Kind { CATCH, BOUNDARY, START }

  public enum Status { WAITING, LATE, FIRED, DONE, UNKNOWN }

  /** A timer event of one process version. */
  record Def(String elementId, String name, Kind kind, boolean interrupting, String waitsOn, String waitsOnName,
      String type, String expression) {}

  public record Timer(String processId, int version, long processInstanceKey, String subjectType, String subjectId,
      String elementId, String name, Kind kind, boolean interrupting, String waitsOn, String waitsOnName, String type,
      String expression, String value, Instant waitingSince, Instant dueAt, Status status, Integer fired,
      Integer repetitions, String note) {}

  public record Group(String processId, String elementId, String name, Kind kind, boolean interrupting,
      String waitsOnName, String type, String expression, long count, Map<Status, Long> byStatus, long late,
      Instant nextDueAt) {}

  public record Overview(Instant at, long total, long late, long dueWithinHour, List<Group> groups, List<Timer> next,
      boolean truncated) {}

  private final CamundaClient camunda;
  private final HeatmapService heatmap;
  private final Map<Long, List<Def>> defsByVersion = new ConcurrentHashMap<>();
  private volatile Overview cached;

  public TimerSchedule(CamundaClient camunda, HeatmapService heatmap) {
    this.camunda = camunda;
    this.heatmap = heatmap;
  }

  public Overview overview() {
    Overview c = cached;
    if (c != null && c.at().plus(CACHE).isAfter(Instant.now())) {
      return c;
    }
    Instant now = Instant.now();
    List<Timer> all = new ArrayList<>();
    boolean truncated = false;
    for (String processId : OpsProcessService.PROCESSES) {
      Result r = collect(processId, null, now);
      all.addAll(r.timers());
      truncated |= r.truncated();
    }
    all.sort(byDue());
    Map<String, List<Timer>> grouped = all.stream()
        .collect(Collectors.groupingBy(t -> t.processId() + "/" + t.elementId(), LinkedHashMap::new, Collectors.toList()));
    List<Group> groups = grouped.values().stream()
        .map(ts -> {
          Timer f = ts.get(0);
          Map<Status, Long> byStatus = new java.util.EnumMap<>(Status.class);
          ts.forEach(t -> byStatus.merge(t.status(), 1L, Long::sum));
          return new Group(f.processId(), f.elementId(), f.name(), f.kind(), f.interrupting(), f.waitsOnName(), f.type(),
              f.expression(), ts.size(), byStatus, ts.stream().filter(t -> t.status() == Status.LATE).count(),
              ts.stream().filter(t -> t.status() == Status.WAITING).map(Timer::dueAt).filter(d -> d != null)
                  .min(Comparator.naturalOrder()).orElse(null));
        })
        .sorted(Comparator.comparing(Group::processId).thenComparing(Group::elementId))
        .toList();
    Instant hour = now.plus(Duration.ofHours(1));
    Overview fresh = new Overview(now, all.size(), all.stream().filter(t -> t.status() == Status.LATE).count(),
        all.stream().filter(t -> t.status() == Status.WAITING && t.dueAt() != null && t.dueAt().isBefore(hour)).count(),
        groups,
        all.stream().filter(t -> t.status() == Status.WAITING || t.status() == Status.LATE || t.status() == Status.UNKNOWN)
            .limit(50).toList(),
        truncated);
    cached = fresh;
    return fresh;
  }

  /** The timers of these process instances (an order's instance and the instances it called). */
  public List<Timer> of(List<Long> processInstanceKeys) {
    Instant now = Instant.now();
    List<Timer> result = new ArrayList<>();
    for (Long key : processInstanceKeys) {
      ProcessInstance pi = camunda.newProcessInstanceGetRequest(key).send().join();
      if (pi.getState() == ProcessInstanceState.ACTIVE) {
        result.addAll(collect(pi.getProcessDefinitionId(), key, now).timers());
      }
    }
    result.sort(byDue());
    return result;
  }

  record Result(List<Timer> timers, boolean truncated) {}

  private Result collect(String processId, Long processInstanceKey, Instant now) {
    List<ProcessDefinition> versions = camunda.newProcessDefinitionSearchRequest()
        .filter(f -> f.processDefinitionId(processId)).page(p -> p.limit(500)).send().join().items();
    Map<Long, Integer> versionByKey = versions.stream()
        .collect(Collectors.toMap(ProcessDefinition::getProcessDefinitionKey, ProcessDefinition::getVersion));
    Set<String> waitsOn = new TreeSet<>();
    boolean startTimer = false;
    for (ProcessDefinition d : versions) {
      for (Def def : defs(d.getProcessDefinitionKey())) {
        if (def.kind() == Kind.START) {
          startTimer = true;
        } else {
          waitsOn.add(def.waitsOn());
        }
      }
    }
    // Per process instance and waited-on element: since when (the earliest active instance of the
    // element, which for a multi-instance activity is its body) and the version
    Map<Long, Map<String, Instant>> since = new HashMap<>();
    Map<Long, Long> definitionOf = new HashMap<>();
    boolean truncated = false;
    for (String elementId : waitsOn) {
      List<ElementInstance> active = camunda.newElementInstanceSearchRequest()
          .filter(f -> {
            f.processDefinitionId(processId).elementId(elementId).state(ElementInstanceState.ACTIVE);
            if (processInstanceKey != null) {
              f.processInstanceKey(processInstanceKey);
            }
          })
          .page(p -> p.limit(PAGE))
          .send().join().items();
      truncated |= active.size() >= PAGE;
      for (ElementInstance e : active) {
        if (e.getStartDate() == null) {
          continue;
        }
        since.computeIfAbsent(e.getProcessInstanceKey(), k -> new HashMap<>())
            .merge(elementId, e.getStartDate().toInstant(), (x, y) -> x.isBefore(y) ? x : y);
        definitionOf.put(e.getProcessInstanceKey(), e.getProcessDefinitionKey());
      }
    }
    Map<Long, Map<String, String>> vars = variables(since.keySet(), versions, definitionOf);
    List<Timer> timers = new ArrayList<>();
    for (var entry : since.entrySet()) {
      long key = entry.getKey();
      long definitionKey = definitionOf.get(key);
      Map<String, String> v = vars.getOrDefault(key, Map.of());
      String subjectVar = InstanceFinder.subjectVariable(processId, v);
      for (Def def : defs(definitionKey)) {
        Instant started = def.kind() == Kind.START ? null : entry.getValue().get(def.waitsOn());
        if (started == null) {
          continue;
        }
        timers.add(timer(processId, versionByKey.getOrDefault(definitionKey, 0), key,
            subjectVar == null ? null : InstanceFinder.SUBJECT_TYPE.get(subjectVar), subjectVar == null ? null : InstanceFinder.unquote(v.get(subjectVar)),
            def, evaluate(def.expression(), v), started, now));
      }
    }
    if (startTimer && processInstanceKey == null) {
      timers.addAll(startTimers(processId, versions, versionByKey, now));
    }
    return new Result(timers, truncated);
  }

  /** A timer start event: the next instance starts one period after the newest one started. */
  private List<Timer> startTimers(String processId, List<ProcessDefinition> versions, Map<Long, Integer> versionByKey,
      Instant now) {
    ProcessDefinition latest = versions.stream().max(Comparator.comparingInt(ProcessDefinition::getVersion)).orElseThrow();
    List<Timer> result = new ArrayList<>();
    List<ProcessInstance> newest = camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId))
        .sort(s -> s.startDate().desc())
        .page(p -> p.limit(1))
        .send().join().items();
    Instant last = newest.isEmpty() || newest.get(0).getStartDate() == null ? null : newest.get(0).getStartDate().toInstant();
    for (Def def : defs(latest.getProcessDefinitionKey())) {
      if (def.kind() == Kind.START) {
        Timer t = timer(processId, latest.getVersion(), 0, null, null, def, def.expression(), last, now);
        result.add(t);
      }
    }
    return result;
  }

  static Timer timer(String processId, int version, long key, String subjectType, String subjectId, Def def,
      String value, Instant since, Instant now) {
    if (value == null || since == null) {
      return new Timer(processId, version, key, subjectType, subjectId, def.elementId(), def.name(), def.kind(),
          def.interrupting(), def.waitsOn(), def.waitsOnName(), def.type(), def.expression(), value, since, null,
          Status.UNKNOWN, null, null, value == null ? "The expression can't be worked out here." : "No instance started yet.");
    }
    try {
      return switch (def.type()) {
        case "timeDate" -> {
          Instant due = OffsetDateTime.parse(value).toInstant();
          yield finish(processId, version, key, subjectType, subjectId, def, value, since, due, now, null, null);
        }
        case "timeCycle" -> {
          Matcher m = REPEAT.matcher(value);
          if (!m.matches()) {
            yield new Timer(processId, version, key, subjectType, subjectId, def.elementId(), def.name(), def.kind(),
                def.interrupting(), def.waitsOn(), def.waitsOnName(), def.type(), def.expression(), value, since, null,
                Status.UNKNOWN, null, null, "Only cycles like R3/PT5M are worked out here.");
          }
          Integer repetitions = m.group(1).isEmpty() ? null : Integer.parseInt(m.group(1));
          Duration period = parseDuration(m.group(2));
          long elapsed = Duration.between(since, now).toMillis();
          int fired = (int) Math.max(0, elapsed / period.toMillis());
          if (repetitions != null && fired >= repetitions) {
            yield new Timer(processId, version, key, subjectType, subjectId, def.elementId(), def.name(), def.kind(),
                def.interrupting(), def.waitsOn(), def.waitsOnName(), def.type(), def.expression(), value, since, null,
                Status.DONE, repetitions, repetitions, "All " + repetitions + " repetitions fired.");
          }
          Instant due = since.plus(period.multipliedBy(fired + 1L));
          yield finish(processId, version, key, subjectType, subjectId, def, value, since, due, now, fired, repetitions);
        }
        default -> finish(processId, version, key, subjectType, subjectId, def, value, since,
            since.plus(parseDuration(value)), now, null, null);
      };
    } catch (DateTimeParseException | ArithmeticException e) {
      return new Timer(processId, version, key, subjectType, subjectId, def.elementId(), def.name(), def.kind(),
          def.interrupting(), def.waitsOn(), def.waitsOnName(), def.type(), def.expression(), value, since, null,
          Status.UNKNOWN, null, null, "Not a date or duration: " + value);
    }
  }

  private static Timer finish(String processId, int version, long key, String subjectType, String subjectId, Def def,
      String value, Instant since, Instant due, Instant now, Integer fired, Integer repetitions) {
    Status status;
    String note = null;
    if (due.isAfter(now)) {
      status = Status.WAITING;
    } else if (!def.interrupting() && def.kind() == Kind.BOUNDARY && !"timeCycle".equals(def.type())) {
      // A non-interrupting one-off timer fired and left the activity running
      status = Status.FIRED;
      note = "Fired; the activity goes on.";
    } else if (due.plus(LATE).isBefore(now)) {
      status = Status.LATE;
      note = "Due " + Duration.between(due, now).toSeconds() + " s ago and still waiting.";
    } else {
      status = Status.WAITING;
      note = "Due now.";
    }
    return new Timer(processId, version, key, subjectType, subjectId, def.elementId(), def.name(), def.kind(),
        def.interrupting(), def.waitsOn(), def.waitsOnName(), def.type(), def.expression(), value, since, due, status,
        fired, repetitions, note);
  }

  /** ISO-8601 durations, also with days ("P3D", "P1DT2H"). */
  static Duration parseDuration(String iso) {
    Duration d = Duration.parse(iso);
    if (d.isZero() || d.isNegative()) {
      throw new ArithmeticException("not a positive duration");
    }
    return d;
  }

  /**
   * The timer's expression with the instance's variables: a literal ("PT10M"), a variable
   * ("=approvalEscalateAfter") or texts and variables joined with + ("=\"R3/\" + approvalRemindEvery").
   * Anything else returns null.
   */
  static String evaluate(String expression, Map<String, String> variables) {
    if (expression == null) {
      return null;
    }
    if (!expression.startsWith("=")) {
      return expression.trim();
    }
    StringBuilder out = new StringBuilder();
    for (String part : splitPlus(expression.substring(1))) {
      String p = part.trim();
      if (p.length() >= 2 && p.startsWith("\"") && p.endsWith("\"")) {
        out.append(p, 1, p.length() - 1);
      } else if (IDENTIFIER.matcher(p).matches() && variables.containsKey(p)) {
        out.append(InstanceFinder.unquote(variables.get(p)));
      } else {
        return null;
      }
    }
    return out.toString();
  }

  private static List<String> splitPlus(String s) {
    List<String> parts = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (char c : s.toCharArray()) {
      if (c == '"') {
        quoted = !quoted;
      }
      if (c == '+' && !quoted) {
        parts.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    parts.add(cur.toString());
    return parts;
  }

  /** The variables the timers' expressions and the subjects use, per instance. */
  private Map<Long, Map<String, String>> variables(Set<Long> keys, List<ProcessDefinition> versions,
      Map<Long, Long> definitionOf) {
    Set<String> names = new TreeSet<>(SUBJECT_VARIABLES);
    definitionOf.values().stream().distinct().forEach(k -> defs(k).forEach(d -> names.addAll(identifiers(d.expression()))));
    Map<Long, Map<String, String>> result = new HashMap<>();
    List<Long> all = new ArrayList<>(keys);
    List<String> nameList = new ArrayList<>(names);
    for (int i = 0; i < all.size(); i += 200) {
      List<Long> batch = all.subList(i, Math.min(all.size(), i + 200));
      camunda.newVariableSearchRequest()
          .filter(f -> f.processInstanceKey(k -> k.in(batch)).name(n -> n.in(nameList)))
          .page(p -> p.limit(Math.min(10_000, batch.size() * nameList.size())))
          .send().join().items()
          .forEach(v -> {
            Map<String, String> m = result.computeIfAbsent(v.getProcessInstanceKey(), k -> new HashMap<>());
            // The instance's own value wins over one in a sub-scope
            if (v.getScopeKey().equals(v.getProcessInstanceKey()) || !m.containsKey(v.getName())) {
              m.put(v.getName(), v.getValue());
            }
          });
    }
    return result;
  }

  static List<String> identifiers(String expression) {
    if (expression == null || !expression.startsWith("=")) {
      return List.of();
    }
    List<String> ids = new ArrayList<>();
    for (String part : splitPlus(expression.substring(1))) {
      String p = part.trim();
      if (IDENTIFIER.matcher(p).matches()) {
        ids.add(p);
      }
    }
    return ids;
  }

  List<Def> defs(long processDefinitionKey) {
    return defsByVersion.computeIfAbsent(processDefinitionKey, k -> defs(BpmnModel.parse(heatmap.xml(k))));
  }

  /** The timer events of a BPMN model and the element each waits on. */
  static List<Def> defs(BpmnModel model) {
    List<Def> defs = new ArrayList<>();
    for (BpmnModel.El el : model.elements().values()) {
      String timer = el.details().get("timer event");
      if (timer == null) {
        continue;
      }
      int space = timer.indexOf(' ');
      String type = space < 0 ? timer : timer.substring(0, space);
      String expression = space < 0 ? null : timer.substring(space + 1);
      switch (el.type()) {
        case "intermediateCatchEvent" -> defs.add(new Def(el.id(), el.name(), Kind.CATCH, true, el.id(), el.name(),
            type, expression));
        case "boundaryEvent" -> {
          String attached = el.details().get("attachedToRef");
          BpmnModel.El host = model.elements().get(attached);
          defs.add(new Def(el.id(), el.name(), Kind.BOUNDARY, !"false".equals(el.details().get("cancelActivity")),
              attached, host == null ? attached : host.name(), type, expression));
        }
        case "startEvent" -> {
          if (el.parent() == null) {
            defs.add(new Def(el.id(), el.name(), Kind.START, false, null, null, type, expression));
          } else {
            // Timer start of an event sub-process: waits while the enclosing scope is active
            BpmnModel.El sub = model.elements().get(el.parent());
            String scope = sub == null ? null : sub.parent();
            if (scope != null) {
              BpmnModel.El host = model.elements().get(scope);
              defs.add(new Def(el.id(), el.name(), Kind.BOUNDARY, !"false".equals(el.details().get("isInterrupting")),
                  scope, host == null ? scope : host.name(), type, expression));
            }
          }
        }
        default -> { }
      }
    }
    return defs;
  }

  private static Comparator<Timer> byDue() {
    return Comparator.comparing(Timer::dueAt, Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparingLong(Timer::processInstanceKey);
  }
}
