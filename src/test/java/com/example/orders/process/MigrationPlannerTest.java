package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Building migration mapping instructions from two BPMN versions. */
class MigrationPlannerTest {

  private static String bpmn(String body) {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
            xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" id="d" targetNamespace="t">
          <bpmn:message id="Message_X" name="X" />
          <bpmn:process id="p" isExecutable="true">
            %s
          </bpmn:process>
          <bpmndi:BPMNDiagram id="Diagram"><bpmndi:BPMNPlane id="Plane" bpmnElement="p" /></bpmndi:BPMNDiagram>
        </bpmn:definitions>
        """.formatted(body);
  }

  private static final String V1 = bpmn("""
      <bpmn:startEvent id="Start" />
      <bpmn:serviceTask id="Task_Pay" />
      <bpmn:userTask id="Task_Approve" />
      <bpmn:serviceTask id="Task_Ship" />
      <bpmn:sequenceFlow id="Flow_1" sourceRef="Start" targetRef="Task_Pay" />
      <bpmn:endEvent id="End" />
      """);

  private static final String V2 = bpmn("""
      <bpmn:startEvent id="Start" />
      <bpmn:serviceTask id="Task_Pay" />
      <bpmn:serviceTask id="Task_Approve" />
      <bpmn:callActivity id="Call_Ship" />
      <bpmn:subProcess id="Sub"><bpmn:receiveTask id="Wait" /></bpmn:subProcess>
      <bpmn:endEvent id="End" />
      """);

  @Test
  void readsOnlyFlowNodes() {
    Map<String, String> nodes = MigrationPlanner.flowNodes(V2);
    assertThat(nodes).containsEntry("Task_Pay", "serviceTask")
        .containsEntry("Call_Ship", "callActivity")
        .containsEntry("Wait", "receiveTask") // inside a sub-process too
        .doesNotContainKeys("p", "Flow_1", "Message_X", "Plane", "d");
  }

  @Test
  void readsTheStepNames() {
    String named = bpmn("""
        <bpmn:serviceTask id="Task_Ship" name="Ship
            order" />
        <bpmn:endEvent id="End" />
        """);
    assertThat(MigrationPlanner.names(named)).containsExactly(Map.entry("Task_Ship", "Ship order"));
  }

  @Test
  void mapsWhatKeptItsIdAndType() {
    Map<String, String> v1 = MigrationPlanner.flowNodes(V1);
    Map<String, String> v2 = MigrationPlanner.flowNodes(V2);
    // Task_Approve changed from a user task to a service task: not mapped, Camunda would refuse it anyway
    assertThat(MigrationPlanner.sameElements(v1, v2)).containsExactly("Start", "Task_Pay", "End");
    assertThat(MigrationPlanner.removed(v1, v2)).containsExactly("Task_Ship");
  }

  @Test
  void refusesSomethingThatIsNotBpmn() {
    assertThatThrownBy(() -> MigrationPlanner.flowNodes("not xml")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> MigrationPlanner.flowNodes(
        "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><x>&e;</x>"))
        .isInstanceOf(IllegalArgumentException.class); // no external entities
  }

  @Test
  void camundasReasonWithoutTheWrapping() {
    String message = String.join("\n",
        "Failed with code 409: 'Conflict'. Details: 'class ProblemDetail {",
        "    title: INVALID_STATE",
        "    detail: Command 'MIGRATE' rejected with code 'INVALID_STATE': Expected to migrate process instance "
            + "'2251799813685527' but no mapping instruction defined for active element with id 'Task_ShipOrder'. "
            + "Elements cannot be migrated without a mapping.",
        "    instance: /v2/process-instances/2251799813685527/migration",
        "}'");
    assertThat(MigrationPlanner.reason(message)).isEqualTo(
        "No mapping instruction defined for active element with id 'Task_ShipOrder'. "
            + "Elements cannot be migrated without a mapping.");
    assertThat(MigrationPlanner.reason("Connection refused")).isEqualTo("Connection refused");
    assertThat(MigrationPlanner.reason(null)).isNotBlank();
  }
}
