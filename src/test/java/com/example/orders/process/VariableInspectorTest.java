package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.ops.RepairEntity;
import com.example.orders.ops.RepairRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.Variable;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

@SuppressWarnings("unchecked")
class VariableInspectorTest {

  private final CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
  private final RepairRepository log = mock(RepairRepository.class);
  private final VariableInspector inspector = new VariableInspector(camunda, log);

  @BeforeEach
  void anOrderWithAnActiveTaskScopeAndAnEndedConnectorScope() {
    ProcessInstance root = mock(ProcessInstance.class);
    when(root.getProcessInstanceKey()).thenReturn(10L);
    when(root.getProcessDefinitionId()).thenReturn("order-process");
    when(root.getState()).thenReturn(ProcessInstanceState.ACTIVE);
    when(camunda.newProcessInstanceGetRequest(10L).send().join()).thenReturn(root);
    List<Variable> variables = List.of(
        variable(1, "orderId", "\"ORD-1\"", 10), variable(2, "shippingAddress", "null", 10),
        variable(3, "item", "{\"sku\":\"SKU-1\"}", 20), variable(4, "url", "\"https://x\"", 30));
    when(camunda.newVariableSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(variables);
    List<ElementInstance> elements = List.of(
        element(20, "Task_Reserve", "Reserve stock", ElementInstanceState.ACTIVE),
        element(30, "Task_Convert", "Convert amount", ElementInstanceState.COMPLETED));
    when(camunda.newElementInstanceSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(elements);
  }

  @Test
  void variablesByScopeWithWhatMayBeChanged() {
    var view = inspector.of(10L);
    assertThat(view.variables()).isEqualTo(4);
    assertThat(view.scopes()).extracting(VariableInspector.ScopeView::name)
        .containsExactly("order-process", "Reserve stock", "Convert amount");
    var root = view.scopes().get(0).variables();
    assertThat(root).filteredOn(v -> v.name().equals("orderId")).singleElement()
        .satisfies(v -> assertThat(v.editable()).isFalse())
        .satisfies(v -> assertThat(v.readOnlyReason()).contains("identifies the order"));
    assertThat(root).filteredOn(v -> v.name().equals("shippingAddress")).singleElement()
        .satisfies(v -> assertThat(v.editable()).isTrue());
    assertThat(view.scopes().get(1).variables().get(0).editable()).isTrue();
    assertThat(view.scopes().get(2).active()).isFalse();
    assertThat(view.scopes().get(2).variables().get(0).readOnlyReason()).isEqualTo("this step has ended");
  }

  @Test
  void settingAVariableOnlyInItsOwnScopeAndOnlyWhileTheScopeRuns() {
    assertThatThrownBy(() -> inspector.set(10L, "ORD-1", 10, "orderId", "\"ORD-2\"", "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("can't be changed");
    assertThatThrownBy(() -> inspector.set(10L, "ORD-1", 10, "shippingAddress", "Main Street 1", "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("not valid JSON");
    assertThatThrownBy(() -> inspector.set(10L, "ORD-1", 30, "url", "\"https://y\"", "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("this step has ended");
    assertThatThrownBy(() -> inspector.set(10L, "ORD-1", 10, "brandNew", "1", "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("only existing variables");
    verify(camunda, never()).newSetVariablesCommand(any(Long.class));

    var set = inspector.set(10L, "ORD-1", 10, "shippingAddress", " \"Main Street 1\" ", "ops");
    assertThat(set.value()).isEqualTo("\"Main Street 1\"");
    verify(camunda.newSetVariablesCommand(10L).variables(Map.<String, Object>of("shippingAddress", "Main Street 1"))).local(true);
    verify(log).save(any(RepairEntity.class));
    // The search still has the old value for a moment: the view shows the new one
    assertThat(inspector.of(10L).scopes().get(0).variables())
        .filteredOn(v -> v.name().equals("shippingAddress")).singleElement()
        .satisfies(v -> assertThat(v.value()).isEqualTo("\"Main Street 1\""));
  }

  private static Variable variable(long key, String name, String value, long scope) {
    Variable v = mock(Variable.class);
    when(v.getVariableKey()).thenReturn(key);
    when(v.getName()).thenReturn(name);
    when(v.getValue()).thenReturn(value);
    when(v.getScopeKey()).thenReturn(scope);
    when(v.getProcessInstanceKey()).thenReturn(10L);
    return v;
  }

  private static ElementInstance element(long key, String id, String name, ElementInstanceState state) {
    ElementInstance e = mock(ElementInstance.class);
    when(e.getElementInstanceKey()).thenReturn(key);
    when(e.getElementId()).thenReturn(id);
    when(e.getElementName()).thenReturn(name);
    when(e.getState()).thenReturn(state);
    when(e.getType()).thenReturn(ElementInstanceType.SERVICE_TASK);
    return e;
  }
}
