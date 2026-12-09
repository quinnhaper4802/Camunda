package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.statistics.response.ProcessElementStatistics;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * What changed between two versions of a process: elements added, removed and changed (name, type,
 * place, Camunda settings), sequence flows added, removed and re-routed, and what that means for
 * the instances still running on the older version when they are migrated by element id.
 */
@Service
public class VersionChanges {

  private final CamundaClient camunda;
  private final HeatmapService heatmap;
  private final Map<Long, BpmnModel> models = new ConcurrentHashMap<>();

  public VersionChanges(CamundaClient camunda, HeatmapService heatmap) {
    this.camunda = camunda;
    this.heatmap = heatmap;
  }

  public record Version(int version, long processDefinitionKey, String versionTag) {}

  public record Field(String field, String before, String after) {}

  public record ElementChange(String elementId, String type, String name, String parent, List<Field> fields,
      long active) {}

  public record FlowChange(String flowId, String from, String to, List<Field> fields) {}

  public record Blocked(String elementId, String name, long active, String reason) {}

  public record Impact(long running, List<Blocked> blocked, long activeAtBlocked, long activeAtChanged) {}

  public record Changes(String processId, List<Integer> versions, Version from, Version to, boolean identical,
      boolean behaviourChanged, List<ElementChange> added, List<ElementChange> removed, List<ElementChange> changed, int unchanged,
      List<FlowChange> flowsAdded, List<FlowChange> flowsRemoved, List<FlowChange> flowsChanged, Impact impact) {}

  public Changes changes(String processId, Integer fromVersion, Integer toVersion) {
    if (!OpsProcessService.PROCESSES.contains(processId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown process: " + processId);
    }
    List<ProcessDefinition> definitions = camunda.newProcessDefinitionSearchRequest()
        .filter(f -> f.processDefinitionId(processId))
        .page(p -> p.limit(500))
        .send().join().items().stream()
        .sorted(Comparator.comparingInt(ProcessDefinition::getVersion))
        .toList();
    if (definitions.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, processId + " is not deployed.");
    }
    int to = toVersion != null ? toVersion : definitions.get(definitions.size() - 1).getVersion();
    ProcessDefinition target = find(definitions, processId, to);
    int from = fromVersion != null ? fromVersion
        : definitions.stream().map(ProcessDefinition::getVersion).filter(v -> v < to).max(Integer::compare)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                processId + " v" + to + " is the first version: nothing to compare it with."));
    if (from == to) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick two different versions.");
    }
    ProcessDefinition source = find(definitions, processId, from);

    // Camunda versions every resource of a deployment again when one of its files changed: then two
    // versions can have the very same BPMN
    boolean identical = heatmap.xml(source.getProcessDefinitionKey()).equals(heatmap.xml(target.getProcessDefinitionKey()));
    BpmnModel a = model(source.getProcessDefinitionKey());
    BpmnModel b = model(target.getProcessDefinitionKey());
    Map<String, Long> active = activeByElement(source.getProcessDefinitionKey());
    Changes diff = compare(a, b, active);
    long running = runningCount(source.getProcessDefinitionKey());
    return new Changes(processId, definitions.stream().map(ProcessDefinition::getVersion).toList(),
        version(source), version(target), identical, diff.behaviourChanged(), diff.added(), diff.removed(), diff.changed(), diff.unchanged(),
        diff.flowsAdded(), diff.flowsRemoved(), diff.flowsChanged(),
        new Impact(running, diff.impact().blocked(), diff.impact().activeAtBlocked(), diff.impact().activeAtChanged()));
  }

  /** The comparison itself, without Camunda (active: element id to instances active there on the older version). */
  static Changes compare(BpmnModel a, BpmnModel b, Map<String, Long> active) {
    List<ElementChange> added = new ArrayList<>();
    List<ElementChange> removed = new ArrayList<>();
    List<ElementChange> changed = new ArrayList<>();
    List<Blocked> blocked = new ArrayList<>();
    int unchanged = 0;
    long activeAtChanged = 0;
    for (BpmnModel.El el : b.elements().values()) {
      if (!a.elements().containsKey(el.id())) {
        added.add(new ElementChange(el.id(), el.type(), el.name(), el.parent(), List.of(), 0));
      }
    }
    for (BpmnModel.El old : a.elements().values()) {
      long here = active.getOrDefault(old.id(), 0L);
      BpmnModel.El now = b.elements().get(old.id());
      if (now == null) {
        removed.add(new ElementChange(old.id(), old.type(), old.name(), old.parent(), List.of(), here));
        if (here > 0) {
          blocked.add(new Blocked(old.id(), old.name(), here,
              "Not in the newer version: an instance waiting here can't be mapped by id."));
        }
        continue;
      }
      List<Field> fields = fields(old, now, a, b);
      if (fields.isEmpty()) {
        unchanged++;
        continue;
      }
      changed.add(new ElementChange(old.id(), now.type(), now.name() == null || now.name().isEmpty() ? old.name() : now.name(),
          now.parent(), fields, here));
      if (here > 0) {
        if (!old.type().equals(now.type())) {
          blocked.add(new Blocked(old.id(), old.name(), here,
              "Changed from " + old.type() + " to " + now.type() + ": Camunda doesn't migrate an element to another type."));
        } else {
          activeAtChanged += here;
        }
      }
    }
    List<FlowChange> flowsAdded = new ArrayList<>();
    List<FlowChange> flowsRemoved = new ArrayList<>();
    List<FlowChange> flowsChanged = new ArrayList<>();
    for (BpmnModel.Flow f : b.flows().values()) {
      if (!a.flows().containsKey(f.id())) {
        flowsAdded.add(new FlowChange(f.id(), label(b, f.source()), label(b, f.target()),
            f.condition() == null ? List.of() : List.of(new Field("condition", null, f.condition()))));
      }
    }
    for (BpmnModel.Flow old : a.flows().values()) {
      BpmnModel.Flow now = b.flows().get(old.id());
      if (now == null) {
        flowsRemoved.add(new FlowChange(old.id(), label(a, old.source()), label(a, old.target()), List.of()));
        continue;
      }
      // Compared by element id: a renamed element doesn't re-route its flows
      List<Field> fields = new ArrayList<>();
      if (!Objects.equals(old.source(), now.source())) {
        fields.add(new Field("from", label(a, old.source()), label(b, now.source())));
      }
      if (!Objects.equals(old.target(), now.target())) {
        fields.add(new Field("to", label(a, old.target()), label(b, now.target())));
      }
      diff(fields, "condition", old.condition(), now.condition());
      if (!fields.isEmpty()) {
        flowsChanged.add(new FlowChange(old.id(), label(b, now.source()), label(b, now.target()), fields));
      }
    }
    long activeAtBlocked = blocked.stream().mapToLong(Blocked::active).sum();
    boolean behaviourChanged = !(added.isEmpty() && removed.isEmpty() && changed.isEmpty() && flowsAdded.isEmpty()
        && flowsRemoved.isEmpty() && flowsChanged.isEmpty());
    return new Changes(null, List.of(), null, null, false, behaviourChanged, added, removed, changed, unchanged, flowsAdded, flowsRemoved,
        flowsChanged, new Impact(0, blocked, activeAtBlocked, activeAtChanged));
  }

  private static List<Field> fields(BpmnModel.El old, BpmnModel.El now, BpmnModel a, BpmnModel b) {
    List<Field> fields = new ArrayList<>();
    diff(fields, "type", old.type(), now.type());
    diff(fields, "name", old.name(), now.name());
    if (!Objects.equals(old.parent(), now.parent())) {
      fields.add(new Field("inside", parentLabel(a, old.parent()), parentLabel(b, now.parent())));
    }
    Set<String> keys = new LinkedHashSet<>(old.details().keySet());
    keys.addAll(now.details().keySet());
    for (String key : keys) {
      diff(fields, key, old.details().get(key), now.details().get(key));
    }
    return fields;
  }

  private static void diff(List<Field> fields, String field, String before, String after) {
    String x = before == null || before.isEmpty() ? null : before;
    String y = after == null || after.isEmpty() ? null : after;
    if (!Objects.equals(x, y)) {
      fields.add(new Field(field, x, y));
    }
  }

  private static String label(BpmnModel m, String id) {
    BpmnModel.El el = m.elements().get(id);
    return el == null || el.name() == null || el.name().isEmpty() ? id : el.name();
  }

  private static String parentLabel(BpmnModel m, String id) {
    return id == null ? null : label(m, id);
  }

  private BpmnModel model(long key) {
    return models.computeIfAbsent(key, k -> BpmnModel.parse(heatmap.xml(k)));
  }

  private Map<String, Long> activeByElement(long processDefinitionKey) {
    List<ProcessElementStatistics> stats = camunda.newProcessDefinitionElementStatisticsRequest(processDefinitionKey)
        .send().join();
    return stats.stream().filter(s -> s.getActive() != null && s.getActive() > 0)
        .collect(Collectors.toMap(ProcessElementStatistics::getElementId, ProcessElementStatistics::getActive, Long::sum));
  }

  private long runningCount(long processDefinitionKey) {
    var page = camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionKey(processDefinitionKey).state(ProcessInstanceState.ACTIVE))
        .page(p -> p.limit(1))
        .send().join().page();
    return page == null || page.totalItems() == null ? 0 : page.totalItems();
  }

  private static ProcessDefinition find(List<ProcessDefinition> definitions, String processId, int version) {
    return definitions.stream().filter(d -> d.getVersion() == version).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, processId + " has no version " + version + "."));
  }

  private static Version version(ProcessDefinition d) {
    return new Version(d.getVersion(), d.getProcessDefinitionKey(), d.getVersionTag());
  }
}
