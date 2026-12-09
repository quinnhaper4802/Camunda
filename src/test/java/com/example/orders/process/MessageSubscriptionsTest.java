package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.ops.RepairEntity;
import com.example.orders.ops.RepairRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.CorrelateMessageResponse;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.MessageSubscription;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.Variable;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.web.server.ResponseStatusException;

class MessageSubscriptionsTest {

  private final CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
  private final RepairRepository log = mock(RepairRepository.class);

  @Test
  void messagesTheirKeysAndTheElementsThatReceiveThemComeFromTheBpmn() throws Exception {
    var uses = MessageSubscriptions.declared(new PathMatchingResourcePatternResolver().getResources("classpath*:camunda/*.bpmn"));
    assertThat(uses).anySatisfy(u -> {
      assertThat(u.messageName()).isEqualTo("CancelOrder");
      assertThat(u.processId()).isEqualTo("order-process");
      assertThat(u.kind()).isEqualTo(MessageSubscriptions.EVENT_SUBPROCESS);
      assertThat(u.correlationKey()).isEqualTo("=orderId");
    });
    assertThat(uses).anySatisfy(u -> {
      assertThat(u.messageName()).isEqualTo("DeliveryConfirmed");
      assertThat(u.processId()).isEqualTo("shipping-process");
      assertThat(u.kind()).isEqualTo(MessageSubscriptions.RECEIVE_TASK);
      assertThat(u.elementName()).isEqualTo("Wait for delivery confirmation");
    });
    assertThat(uses).anySatisfy(u -> {
      assertThat(u.messageName()).isEqualTo("LowStock");
      assertThat(u.kind()).isEqualTo(MessageSubscriptions.START);
    });
    assertThat(uses).anySatisfy(u -> {
      assertThat(u.messageName()).isEqualTo("QuoteReceived");
      assertThat(u.kind()).isEqualTo(MessageSubscriptions.CATCH);
      assertThat(u.correlationKey()).isEqualTo("=rfqId + \":\" + supplier");
    });
    // The subscription process can be cancelled while waiting and while paused: two elements, one message
    assertThat(uses.stream().filter(u -> u.messageName().equals("SubscriptionCancel"))).hasSize(2);
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyRunningOrderListensForBothEventSubProcessMessagesEvenIfTheSearchListsOnlyOne() throws Exception {
    var messages = new MessageSubscriptions(camunda, log);
    ProcessInstance root = mock(ProcessInstance.class);
    when(root.getProcessInstanceKey()).thenReturn(10L);
    when(root.getProcessDefinitionId()).thenReturn("order-process");
    when(root.getState()).thenReturn(ProcessInstanceState.ACTIVE);
    when(camunda.newProcessInstanceGetRequest(10L).send().join()).thenReturn(root);
    MessageSubscription onlyOne = mock(MessageSubscription.class);
    when(onlyOne.getProcessDefinitionId()).thenReturn("order-process");
    when(onlyOne.getElementId()).thenReturn("StartEvent_AddressChange");
    when(onlyOne.getMessageName()).thenReturn("AddressChangeRequested");
    List<MessageSubscription> open = List.of(onlyOne);
    when(camunda.newMessageSubscriptionSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(open);
    Variable orderId = mock(Variable.class);
    when(orderId.getValue()).thenReturn("\"ORD-1\"");
    List<Variable> variables = List.of(orderId);
    when(camunda.newVariableSearchRequest().filter(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(variables);

    var result = messages.of(10L);
    assertThat(result.waiting()).extracting(MessageSubscriptions.Waiting::messageName)
        .containsExactlyInAnyOrder("AddressChangeRequested", "CancelOrder");
    assertThat(result.waiting()).allSatisfy(w -> assertThat(w.correlationKey()).isEqualTo("ORD-1"));
    assertThat(messages.keyValue(10L, "=rfqId + \":\" + supplier")).isEqualTo("=rfqId + \":\" + supplier");
  }

  @Test
  void onlyMessagesThatAnInstanceWaitsForCanBeSent() throws Exception {
    var messages = new MessageSubscriptions(camunda, log);
    assertThatThrownBy(() -> messages.correlate("LowStock", "SKU-1", Map.of(), "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("starts new process instances");
    assertThatThrownBy(() -> messages.correlate("NoSuchMessage", "x", Map.of(), "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("don't use a message");
    assertThatThrownBy(() -> messages.correlate("CancelOrder", "ORD-1", Map.of("1bad", true), "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Variables");
    verify(camunda, never()).newCorrelateMessageCommand();
  }

  @Test
  void aCorrelatedMessageIsLoggedAndNobodyWaitingIs404() throws Exception {
    var messages = new MessageSubscriptions(camunda, log);
    CorrelateMessageResponse response = mock(CorrelateMessageResponse.class);
    when(response.getProcessInstanceKey()).thenReturn(77L);
    when(response.getMessageKey()).thenReturn(5L);
    when(camunda.newCorrelateMessageCommand().messageName("DeliveryConfirmed").correlationKey("ORD-1")
        .variables(anyMap()).send().join()).thenReturn(response);
    var sent = messages.correlate("DeliveryConfirmed", "ORD-1", Map.of("trackingNumber", "T-1"), "ops");
    assertThat(sent.processInstanceKey()).isEqualTo(77L);
    assertThat(sent.processId()).isEqualTo("shipping-process");
    assertThat(sent.orderId()).isEqualTo("ORD-1");
    verify(log).save(any(RepairEntity.class));

    ProblemException notFound = new ProblemException(404, "Not Found", mock(ProblemDetail.class));
    when(camunda.newCorrelateMessageCommand().messageName("DeliveryConfirmed").correlationKey("ORD-2")
        .variables(anyMap()).send().join()).thenThrow(notFound);
    assertThatThrownBy(() -> messages.correlate("DeliveryConfirmed", "ORD-2", null, "ops"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("No process instance waits");
  }
}
