package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** Which steps an instance can be moved to, and the variables that can come along. */
class StepMoverTest {

  private final StepMover mover = new StepMover(null, null, null);

  @Test
  void targetsLeaveOutWhatCamundaCantActivate() {
    String xml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
            xmlns:zeebe="http://camunda.org/schema/zeebe/1.0" id="d" targetNamespace="t">
          <bpmn:process id="p" isExecutable="true">
            <bpmn:startEvent id="Start" />
            <bpmn:serviceTask id="Charge" name="Charge card" />
            <bpmn:boundaryEvent id="Late" attachedToRef="Charge" />
            <bpmn:exclusiveGateway id="Paid" name="Paid?" />
            <bpmn:subProcess id="Pack" name="Pack">
              <bpmn:startEvent id="PackStart" />
              <bpmn:userTask id="PackItem" name="Pack item" />
            </bpmn:subProcess>
            <bpmn:subProcess id="PerItem" name="Per item">
              <bpmn:multiInstanceLoopCharacteristics>
                <bpmn:extensionElements><zeebe:loopCharacteristics inputCollection="=items" inputElement="item" /></bpmn:extensionElements>
              </bpmn:multiInstanceLoopCharacteristics>
              <bpmn:serviceTask id="Reserve" name="Reserve" />
            </bpmn:subProcess>
            <bpmn:subProcess id="OnRecall" triggeredByEvent="true">
              <bpmn:serviceTask id="Notify" name="Notify" />
            </bpmn:subProcess>
            <bpmn:endEvent id="Done" name="Done" />
          </bpmn:process>
        </bpmn:definitions>
        """;
    var targets = StepMover.targets(BpmnModel.parse(xml));
    assertThat(targets).extracting(StepMover.Target::elementId)
        .containsExactly("Charge", "Paid", "Pack", "PackItem", "PerItem", "Done");
    assertThat(targets).filteredOn(t -> t.elementId().equals("PackItem")).singleElement()
        .extracting(StepMover.Target::inside).isEqualTo("Pack");
  }

  @Test
  void variablesAreAJsonObjectWithAllowedNames() {
    assertThat(mover.variables(null)).isEmpty();
    assertThat(mover.variables(" ")).isEmpty();
    assertThat(mover.variables("{\"approved\": true, \"note\": \"by phone\"}")).containsEntry("approved", true)
        .containsEntry("note", "by phone");
    assertThatThrownBy(() -> mover.variables("[1]")).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("JSON object");
    assertThatThrownBy(() -> mover.variables("{\"1x\": 1}")).hasMessageContaining("Not a variable name");
    assertThatThrownBy(() -> mover.variables("{\"orderId\": \"ORD-X\"}")).hasMessageContaining("orderId can't be set");
  }
}
