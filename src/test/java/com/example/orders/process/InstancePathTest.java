package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.ProcessInstanceSequenceFlow;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

@SuppressWarnings("unchecked")
class InstancePathTest {

  private final CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);

  @Test
  void elementsWithHowOftenAndHowTheyEndedFlowsTakenAndTheOpenIncident() {
    ProcessInstance root = mock(ProcessInstance.class);
    when(root.getProcessInstanceKey()).thenReturn(10L);
    when(root.getProcessDefinitionId()).thenReturn("order-process");
    when(root.getProcessDefinitionKey()).thenReturn(99L);
    when(root.getProcessDefinitionVersion()).thenReturn(7);
    when(root.getState()).thenReturn(ProcessInstanceState.ACTIVE);
    when(camunda.newProcessInstanceGetRequest(10L).send().join()).thenReturn(root);
    List<ElementInstance> elements = List.of(
        element("order-process", ElementInstanceType.PROCESS, ElementInstanceState.ACTIVE),
        element("Task_ReserveStock", ElementInstanceType.MULTI_INSTANCE_BODY, ElementInstanceState.COMPLETED),
        element("Task_ReserveStock", ElementInstanceType.SERVICE_TASK, ElementInstanceState.COMPLETED),
        element("Task_ReserveStock", ElementInstanceType.SERVICE_TASK, ElementInstanceState.COMPLETED),
        element("Task_Remind", ElementInstanceType.SERVICE_TASK, ElementInstanceState.TERMINATED),
        element("Task_Charge", ElementInstanceType.SERVICE_TASK, ElementInstanceState.ACTIVE));
    when(camunda.newElementInstanceSearchRequest().filter(any(Consumer.class)).sort(any(Consumer.class))
        .page(any(Consumer.class)).send().join().items()).thenReturn(elements);
    Incident incident = mock(Incident.class);
    when(incident.getElementId()).thenReturn("Task_Charge");
    when(incident.getErrorMessage()).thenReturn("card service down");
    List<Incident> incidents = List.of(incident);
    when(camunda.newIncidentSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(incidents);
    ProcessInstanceSequenceFlow f1 = mock(ProcessInstanceSequenceFlow.class);
    when(f1.getElementId()).thenReturn("Flow_A");
    ProcessInstanceSequenceFlow f2 = mock(ProcessInstanceSequenceFlow.class);
    when(f2.getElementId()).thenReturn("Flow_A");
    List<ProcessInstanceSequenceFlow> flows = List.of(f1, f2);
    when(camunda.newProcessInstanceSequenceFlowsRequest(10L).send().join()).thenReturn(flows);

    var path = new InstancePath(camunda).of(10L, null);
    assertThat(path.available()).isTrue();
    assertThat(path.processDefinitionKey()).isEqualTo(99L);
    assertThat(path.flows()).containsExactly("Flow_A");
    assertThat(path.steps()).extracting(InstancePath.Step::elementId).containsExactly("Task_ReserveStock", "Task_Remind", "Task_Charge");
    // Two iterations of the multi-instance, not counting its body
    assertThat(path.steps().get(0).completed()).isEqualTo(2);
    assertThat(path.steps().get(1).terminated()).isEqualTo(1);
    assertThat(path.steps().get(2).active()).isEqualTo(1);
    assertThat(path.steps().get(2).incident()).isEqualTo("card service down");
    assertThat(new InstancePath(camunda).of(10L, 12345L).available()).isFalse();
  }

  private static ElementInstance element(String id, ElementInstanceType type, ElementInstanceState state) {
    ElementInstance e = mock(ElementInstance.class);
    when(e.getElementId()).thenReturn(id);
    when(e.getElementName()).thenReturn(id);
    when(e.getType()).thenReturn(type);
    when(e.getState()).thenReturn(state);
    return e;
  }
}
