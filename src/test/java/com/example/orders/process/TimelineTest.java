package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class TimelineTest {

  private static final Instant T0 = Instant.parse("2026-12-09T12:00:00Z");

  @Test
  void durationIsUntilNowWhileRunningAndNeverNegative() {
    Instant now = Instant.parse("2026-12-09T12:00:00Z");
    assertThat(Timeline.duration(now.minusSeconds(90), now.minusSeconds(30), now)).isEqualTo(60_000L);
    assertThat(Timeline.duration(now.minusSeconds(90), null, now)).isEqualTo(90_000L);
    assertThat(Timeline.duration(null, now, now)).isNull();
    // Clocks of the engine and the app can differ a little
    assertThat(Timeline.duration(now.plusSeconds(1), null, now)).isZero();
  }

  @Test
  @SuppressWarnings("unchecked")
  void stepsOfTheOrderAndTheProcessItCalledInOrderWithIncidentsAndTheSlowest() {
    CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
    ProcessInstance root = instance(1L, "order-process", 0, 300);
    ProcessInstance child = instance(2L, "shipping-process", 100, 250);
    when(camunda.newProcessInstanceGetRequest(anyLong()).send().join()).thenReturn(root);
    when(camunda.newProcessInstanceSearchRequest().filter(any(Consumer.class)).send().join().items())
        .thenReturn(List.of(child), List.of());
    List<ElementInstance> rootSteps = List.of(
        element(10L, "StartEvent_1", ElementInstanceType.START_EVENT, 0, 0),
        element(11L, "Flow_1", ElementInstanceType.SEQUENCE_FLOW, 0, 0),
        element(12L, "Approve order", ElementInstanceType.USER_TASK, 1, 90),
        element(13L, "Gateway_1", ElementInstanceType.EXCLUSIVE_GATEWAY, 90, 90),
        element(14L, "Ship", ElementInstanceType.CALL_ACTIVITY, 100, 250));
    List<ElementInstance> childSteps = List.of(element(20L, "Ship order", ElementInstanceType.SERVICE_TASK, 101, 160));
    when(camunda.newElementInstanceSearchRequest().filter(any(Consumer.class)).sort(any(Consumer.class))
        .page(any(Consumer.class)).send().join().items())
        .thenReturn(rootSteps, childSteps);
    Incident incident = mock(Incident.class);
    when(incident.getElementInstanceKey()).thenReturn(20L);
    when(incident.getState()).thenReturn(IncidentState.RESOLVED);
    when(incident.getErrorMessage()).thenReturn("Carrier API down");
    when(incident.getCreationTime()).thenReturn(at(120));
    when(camunda.newIncidentSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(List.of(), List.of(incident));

    Timeline.View view = new Timeline(camunda).of(1L);

    assertThat(view.available()).isTrue();
    assertThat(view.instances()).extracting(Timeline.InstanceView::processId).containsExactly("order-process", "shipping-process");
    assertThat(view.instances().get(0).durationMs()).isEqualTo(300_000L);
    // Flows and gateways are left out; the child's step sits between its call activity and later steps
    assertThat(view.entries()).extracting(Timeline.Entry::name)
        .containsExactly("StartEvent_1", "Approve order", "Ship", "Ship order");
    Timeline.Entry ship = view.entries().get(3);
    assertThat(ship.depth()).isEqualTo(1);
    assertThat(ship.incident().message()).isEqualTo("Carrier API down");
    assertThat(ship.incident().state()).isEqualTo("RESOLVED");
    // The call activity contains the shipping steps: it isn't one of the slowest steps itself
    assertThat(view.slowest()).extracting(Timeline.Entry::name).containsExactly("Approve order", "Ship order", "StartEvent_1");
  }

  private static ProcessInstance instance(long key, String processId, int startSecond, int endSecond) {
    ProcessInstance p = mock(ProcessInstance.class);
    when(p.getProcessInstanceKey()).thenReturn(key);
    when(p.getProcessDefinitionId()).thenReturn(processId);
    when(p.getProcessDefinitionVersion()).thenReturn(3);
    when(p.getStartDate()).thenReturn(at(startSecond));
    when(p.getEndDate()).thenReturn(at(endSecond));
    return p;
  }

  private static ElementInstance element(long key, String name, ElementInstanceType type, int startSecond, int endSecond) {
    ElementInstance e = mock(ElementInstance.class);
    when(e.getElementInstanceKey()).thenReturn(key);
    when(e.getElementId()).thenReturn(name.replace(' ', '_'));
    when(e.getElementName()).thenReturn(name);
    when(e.getType()).thenReturn(type);
    when(e.getState()).thenReturn(ElementInstanceState.COMPLETED);
    when(e.getStartDate()).thenReturn(at(startSecond));
    when(e.getEndDate()).thenReturn(at(endSecond));
    return e;
  }

  private static OffsetDateTime at(int second) {
    return T0.plusSeconds(second).atOffset(ZoneOffset.UTC);
  }
}
