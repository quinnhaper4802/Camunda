package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Comparing two versions of a process, element by element. */
class VersionChangesTest {

  private static String bpmn(String body) {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
            xmlns:zeebe="http://camunda.org/schema/zeebe/1.0" id="d" targetNamespace="t">
          <bpmn:message id="Msg" name="Paid">
            <bpmn:extensionElements><zeebe:subscription correlationKey="=orderId" /></bpmn:extensionElements>
          </bpmn:message>
          <bpmn:process id="p" isExecutable="true">
        %s
          </bpmn:process>
        </bpmn:definitions>
        """.formatted(body);
  }

  private static final String V1 = bpmn("""
        <bpmn:startEvent id="Start" />
        <bpmn:serviceTask id="Charge" name="Charge card">
          <bpmn:extensionElements>
            <zeebe:taskDefinition type="charge" retries="3" />
            <zeebe:ioMapping><zeebe:input source="=amount" target="total" /></zeebe:ioMapping>
          </bpmn:extensionElements>
        </bpmn:serviceTask>
        <bpmn:boundaryEvent id="Late" attachedToRef="Charge">
          <bpmn:timerEventDefinition><bpmn:timeDuration>PT5M</bpmn:timeDuration></bpmn:timerEventDefinition>
        </bpmn:boundaryEvent>
        <bpmn:serviceTask id="Check" name="Check">
          <bpmn:extensionElements><zeebe:taskDefinition type="check" /></bpmn:extensionElements>
        </bpmn:serviceTask>
        <bpmn:receiveTask id="Wait" name="Wait for payment" messageRef="Msg" />
        <bpmn:serviceTask id="Old" name="Old step" />
        <bpmn:sequenceFlow id="F1" sourceRef="Start" targetRef="Charge" />
        <bpmn:sequenceFlow id="F2" sourceRef="Charge" targetRef="Old">
          <bpmn:conditionExpression>=total &gt; 10</bpmn:conditionExpression>
        </bpmn:sequenceFlow>
        <bpmn:sequenceFlow id="F3" sourceRef="Old" targetRef="Wait" />
      """);

  private static final String V2 = bpmn("""
        <bpmn:startEvent id="Start" />
        <bpmn:serviceTask id="Charge" name="Charge the card">
          <bpmn:extensionElements>
            <zeebe:taskDefinition type="charge-v2" retries="3" />
            <zeebe:ioMapping><zeebe:input source="=amount" target="total" /></zeebe:ioMapping>
          </bpmn:extensionElements>
        </bpmn:serviceTask>
        <bpmn:boundaryEvent id="Late" attachedToRef="Charge">
          <bpmn:timerEventDefinition><bpmn:timeDuration>PT10M</bpmn:timeDuration></bpmn:timerEventDefinition>
        </bpmn:boundaryEvent>
        <bpmn:userTask id="Check" name="Check">
          <bpmn:extensionElements><zeebe:userTask /></bpmn:extensionElements>
        </bpmn:userTask>
        <bpmn:receiveTask id="Wait" name="Wait for payment" messageRef="Msg" />
        <bpmn:subProcess id="Sub" name="Approve">
          <bpmn:userTask id="Approve" name="Approve order" />
        </bpmn:subProcess>
        <bpmn:sequenceFlow id="F1" sourceRef="Start" targetRef="Charge" />
        <bpmn:sequenceFlow id="F2" sourceRef="Charge" targetRef="Sub">
          <bpmn:conditionExpression>=total &gt; 20</bpmn:conditionExpression>
        </bpmn:sequenceFlow>
      """);

  @Test
  void readsCamundaSettingsPerElement() {
    BpmnModel m = BpmnModel.parse(V1);
    assertThat(m.elements().get("Charge").details())
        .containsEntry("job type", "retries 3, type charge")
        .containsEntry("input mapping total", "=amount");
    assertThat(m.elements().get("Late").details())
        .containsEntry("timer event", "timeDuration PT5M")
        .containsEntry("attachedToRef", "Charge");
    assertThat(m.elements().get("Wait").details()).as("a changed message is a change")
        .containsExactly(java.util.Map.entry("message", "Paid, key =orderId"));
    assertThat(m.flows().get("F2").condition()).isEqualTo("=total > 10");
    assertThat(BpmnModel.parse(V2).elements().get("Approve").parent()).isEqualTo("Sub");
  }

  @Test
  void comparesElementsAndFlowsAndTellsWhichRunningInstancesAreBlocked() {
    var c = VersionChanges.compare(BpmnModel.parse(V1), BpmnModel.parse(V2),
        Map.of("Charge", 2L, "Old", 3L, "Check", 1L, "Wait", 4L));

    assertThat(c.added()).extracting(VersionChanges.ElementChange::elementId).containsExactlyInAnyOrder("Sub", "Approve");
    assertThat(c.added()).filteredOn(e -> e.elementId().equals("Approve")).singleElement()
        .extracting(VersionChanges.ElementChange::parent).isEqualTo("Sub");
    assertThat(c.removed()).singleElement().satisfies(e -> {
      assertThat(e.elementId()).isEqualTo("Old");
      assertThat(e.active()).isEqualTo(3);
    });
    assertThat(c.changed()).extracting(VersionChanges.ElementChange::elementId).containsExactlyInAnyOrder("Charge", "Late", "Check");
    var charge = c.changed().stream().filter(e -> e.elementId().equals("Charge")).findFirst().orElseThrow();
    assertThat(charge.fields()).extracting(VersionChanges.Field::field).containsExactly("name", "job type");
    assertThat(charge.fields().get(1).after()).isEqualTo("retries 3, type charge-v2");
    var late = c.changed().stream().filter(e -> e.elementId().equals("Late")).findFirst().orElseThrow();
    assertThat(late.fields()).singleElement().satisfies(f -> {
      assertThat(f.before()).isEqualTo("timeDuration PT5M");
      assertThat(f.after()).isEqualTo("timeDuration PT10M");
    });
    assertThat(c.unchanged()).isEqualTo(2); // Start, Wait

    assertThat(c.flowsRemoved()).extracting(VersionChanges.FlowChange::flowId).containsExactly("F3");
    // F1 only points at the renamed "Charge": not a change
    assertThat(c.flowsChanged()).singleElement().satisfies(f -> {
      assertThat(f.flowId()).isEqualTo("F2");
      assertThat(f.fields()).extracting(VersionChanges.Field::field).containsExactly("to", "condition");
      assertThat(f.fields().get(0).before()).isEqualTo("Old step");
      assertThat(f.fields().get(0).after()).isEqualTo("Approve");
    });

    // Old was removed (3 waiting there) and Check changed its type (1 there): those can't move by id;
    // Charge changed its settings only (2 there): they move and then run the new settings
    assertThat(c.impact().blocked()).extracting(VersionChanges.Blocked::elementId).containsExactly("Check", "Old");
    assertThat(c.impact().activeAtBlocked()).isEqualTo(4);
    assertThat(c.impact().activeAtChanged()).isEqualTo(2);
  }
}
