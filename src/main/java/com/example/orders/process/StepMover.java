package com.example.orders.process;

import com.example.orders.ops.RepairEntity;
import com.example.orders.ops.RepairRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.ModifyProcessInstanceCommandStep1;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Moves an order's instance to another step: process instance modification, the way Operate does it.
 * One command terminates the element instances picked and activates the target element (with
 * variables if given); Camunda applies all of it or nothing. For repairs the fixed buttons don't
 * cover, such as sending an order back to a step that went wrong.
 */
@Service
public class StepMover {

  private static final Logger LOG = LoggerFactory.getLogger(StepMover.class);
  static final int MAX_VARIABLES = 20;
  static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
  /** Elements Camunda can activate by modification. Start and boundary events can't be. */
  static final Set<String> ACTIVATABLE = Set.of("task", "serviceTask", "userTask", "sendTask", "receiveTask",
      "scriptTask", "businessRuleTask", "manualTask", "callActivity", "subProcess", "adHocSubProcess",
      "intermediateCatchEvent", "intermediateThrowEvent", "endEvent", "exclusiveGateway", "parallelGateway",
      "inclusiveGateway", "eventBasedGateway");

  private final CamundaClient camunda;
  private final HeatmapService heatmap;
  private final RepairRepository log;
  private final ObjectMapper json = new ObjectMapper();

  public StepMover(CamundaClient camunda, HeatmapService heatmap, RepairRepository log) {
    this.camunda = camunda;
    this.heatmap = heatmap;
    this.log = log;
  }

  public record Instance(String processId, long processInstanceKey, int version, boolean root) {}

  public record Active(long elementInstanceKey, String elementId, String name, String type) {}

  public record Target(String elementId, String name, String type, String inside) {}

  public record Options(boolean available, String message, String processId, long processInstanceKey, int version,
      List<Instance> instances, List<Active> active, List<Target> targets) {}

  public record Moved(long processInstanceKey, String activated, List<String> terminated, int variables,
      String message) {}

  public Options options(Long rootKey, Long instanceKey) {
    if (rootKey == null) {
      return new Options(false, "The process instance has not been registered yet.", null, 0, 0, List.of(), List.of(), List.of());
    }
    List<Instance> instances = instances(rootKey);
    if (instances.isEmpty()) {
      return new Options(false, "The order's process has ended: there is nothing to move.", null, rootKey, 0,
          List.of(), List.of(), List.of());
    }
    Instance chosen = instanceKey == null ? instances.get(0)
        : instances.stream().filter(i -> i.processInstanceKey() == instanceKey).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Not a running instance of this order."));
    ProcessInstance pi = camunda.newProcessInstanceGetRequest(chosen.processInstanceKey()).send().join();
    BpmnModel model = BpmnModel.parse(heatmap.xml(pi.getProcessDefinitionKey()));
    return new Options(true, null, chosen.processId(), chosen.processInstanceKey(), chosen.version(), instances,
        active(chosen.processInstanceKey(), model), targets(model));
  }

  public Moved move(Long rootKey, String subject, long instanceKey, String activate, List<Long> terminate,
      String variablesJson, String operator) {
    Options o = options(rootKey, instanceKey);
    if (!o.available()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, o.message());
    }
    Target target = o.targets().stream().filter(t -> t.elementId().equals(activate)).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
            activate + " can't be activated in " + o.processId() + " v" + o.version()
                + " (start and boundary events, and steps inside a multi-instance or event sub-process, can't)."));
    Map<Long, Active> active = o.active().stream()
        .collect(Collectors.toMap(Active::elementInstanceKey, a -> a, (a, b) -> a, LinkedHashMap::new));
    List<Long> toTerminate = terminate == null ? List.of() : terminate.stream().distinct().toList();
    for (Long key : toTerminate) {
      if (!active.containsKey(key)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "Element instance " + key + " is not active in this instance (anymore).");
      }
    }
    Map<String, Object> variables = variables(variablesJson);

    ModifyProcessInstanceCommandStep1.ModifyProcessInstanceCommandStep3 activation =
        camunda.newModifyProcessInstanceCommand(instanceKey).activateElement(activate);
    if (!variables.isEmpty()) {
      // In the process's scope, so the rest of the process sees them
      activation = activation.withVariables(variables, o.processId());
    }
    ModifyProcessInstanceCommandStep1.ModifyProcessInstanceCommandStep2 command = activation;
    for (Long key : toTerminate) {
      command = command.and().terminateElement(key);
    }
    try {
      command.send().join();
    } catch (ClientException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Camunda refused: " + MigrationPlanner.reason(e.getMessage()));
    }

    List<String> terminatedNames = toTerminate.stream().map(k -> label(active.get(k))).toList();
    String detail = (terminatedNames.isEmpty() ? "Started " : "Moved " + o.processId() + " from "
        + String.join(", ", terminatedNames) + " to ") + label(target)
        + (terminatedNames.isEmpty() ? " in " + o.processId() + " (the other steps go on)" : "")
        + (variables.isEmpty() ? "" : " with " + String.join(", ", variables.keySet()));
    log.save(new RepairEntity("REP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), subject,
        o.processId(), instanceKey, "MOVE_TOKEN", detail, operator));
    LOG.info("[modify] {} {} by {}", subject, detail, operator);
    return new Moved(instanceKey, activate, terminatedNames, variables.size(), detail);
  }

  /** The order's running instances: its order-process instance first, then the instances it called. */
  private List<Instance> instances(long rootKey) {
    List<Instance> result = new ArrayList<>();
    ProcessInstance root = camunda.newProcessInstanceGetRequest(rootKey).send().join();
    if (root.getState() == ProcessInstanceState.ACTIVE) {
      result.add(new Instance(root.getProcessDefinitionId(), rootKey, root.getProcessDefinitionVersion(), true));
    }
    camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(rootKey).state(ProcessInstanceState.ACTIVE))
        .send().join().items()
        .forEach(c -> result.add(new Instance(c.getProcessDefinitionId(), c.getProcessInstanceKey(),
            c.getProcessDefinitionVersion(), false)));
    return result;
  }

  private List<Active> active(long instanceKey, BpmnModel model) {
    return camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(instanceKey).state(ElementInstanceState.ACTIVE))
        .page(p -> p.limit(200))
        .send().join().items().stream()
        .filter(e -> e.getType() != ElementInstanceType.PROCESS)
        .sorted(Comparator.comparing(ElementInstance::getStartDate, Comparator.nullsLast(Comparator.naturalOrder())))
        .map(e -> {
          BpmnModel.El el = model.elements().get(e.getElementId());
          String name = el != null && el.name() != null && !el.name().isEmpty() ? el.name() : e.getElementName();
          return new Active(e.getElementInstanceKey(), e.getElementId(), name, String.valueOf(e.getType()));
        })
        .toList();
  }

  /** Elements that can be activated: not start or boundary events, not inside a multi-instance or event sub-process. */
  static List<Target> targets(BpmnModel model) {
    List<Target> targets = new ArrayList<>();
    for (BpmnModel.El el : model.elements().values()) {
      if (!ACTIVATABLE.contains(el.type()) || blockedScope(model, el)) {
        continue;
      }
      if ("subProcess".equals(el.type()) && "true".equals(el.details().get("triggeredByEvent"))) {
        continue;
      }
      BpmnModel.El parent = el.parent() == null ? null : model.elements().get(el.parent());
      targets.add(new Target(el.id(), el.name(), el.type(),
          parent == null ? null : parent.name() == null || parent.name().isEmpty() ? parent.id() : parent.name()));
    }
    return targets;
  }

  private static boolean blockedScope(BpmnModel model, BpmnModel.El el) {
    for (String p = el.parent(); p != null; ) {
      BpmnModel.El scope = model.elements().get(p);
      if (scope == null) {
        return false;
      }
      if (scope.details().containsKey("multi-instance") || "true".equals(scope.details().get("triggeredByEvent"))) {
        return true;
      }
      p = scope.parent();
    }
    return false;
  }

  Map<String, Object> variables(String variablesJson) {
    if (variablesJson == null || variablesJson.isBlank()) {
      return Map.of();
    }
    Map<String, Object> map;
    try {
      map = json.readValue(variablesJson, new TypeReference<LinkedHashMap<String, Object>>() {});
    } catch (JsonProcessingException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Variables must be a JSON object, like {\"approved\": true}.");
    }
    if (map.size() > MAX_VARIABLES) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At most " + MAX_VARIABLES + " variables.");
    }
    for (String name : map.keySet()) {
      if (!NAME.matcher(name).matches()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Not a variable name: " + name);
      }
      if (VariableInspector.READ_ONLY.containsKey(name)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " can't be set: " + VariableInspector.READ_ONLY.get(name) + ".");
      }
    }
    return map;
  }

  private static String label(Active a) {
    return a.name() == null || a.name().isEmpty() ? a.elementId() : "\"" + a.name() + "\"";
  }

  private static String label(Target t) {
    return t.name() == null || t.name().isEmpty() ? t.elementId() : "\"" + t.name() + "\"";
  }
}
