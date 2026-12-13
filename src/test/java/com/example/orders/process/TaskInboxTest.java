package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.orders.order.OrderRepository;
import com.example.orders.returns.ReturnRepository;
import com.example.orders.support.SupportCaseRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.UserTask;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The inbox's own rules: take-over needs override, and its recent changes win over lagging search data. */
class TaskInboxTest {

  private final CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
  private final OrderRepository orders = mock(OrderRepository.class);
  private TaskInbox inbox;
  private UserTask task;

  @BeforeEach
  void setUp() {
    inbox = new TaskInbox(camunda, orders, mock(ReturnRepository.class), mock(SupportCaseRepository.class),
        mock(com.example.orders.stockcount.StockCountRepository.class));
    task = mock(UserTask.class);
    when(task.getUserTaskKey()).thenReturn(42L);
    when(task.getName()).thenReturn("Approve order");
    when(task.getBpmnProcessId()).thenReturn("order-process");
    when(task.getProcessInstanceKey()).thenReturn(7L);
    when(task.getState()).thenReturn(UserTaskState.CREATED);
    when(task.getPriority()).thenReturn(50);
    when(task.getCandidateGroups()).thenReturn(List.of("approvers"));
    when(task.getCreationDate()).thenReturn(OffsetDateTime.now().minusHours(1));
    when(camunda.newUserTaskGetRequest(anyLong()).send().join()).thenReturn(task);
    when(orders.findOrderIdByProcessInstanceKey(7L)).thenReturn(Optional.of("ORD-1"));
  }

  @Test
  void aTaskClaimedJustNowIsNotFreeEvenIfTheSearchDataStillSaysSo() {
    assertThat(inbox.assign(42L, "Anna", false).assignee()).isEqualTo("Anna");
    // The search data still shows no assignee: the inbox remembers the claim
    assertThat(inbox.get(42L).assignee()).isEqualTo("Anna");
    assertThatThrownBy(() -> inbox.assign(42L, "Ben", false))
        .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    assertThat(inbox.assign(42L, "Ben", true).assignee()).isEqualTo("Ben");
    assertThat(inbox.unassign(42L).assignee()).isNull();
    assertThat(inbox.get(42L).assignee()).isNull();
  }

  @Test
  void claimingYourOwnTaskAgainIsFine() {
    when(task.getAssignee()).thenReturn("anna");
    assertThat(inbox.assign(42L, "Anna", false).assignee()).isEqualTo("Anna");
  }

  @Test
  void priorityAndDueDateChangesShowAtOnce() {
    var due = java.time.Instant.now().minusSeconds(60);
    var view = inbox.update(42L, 90, due, false);
    assertThat(view.priority()).isEqualTo(90);
    assertThat(view.overdue()).isTrue();
    assertThat(inbox.get(42L).priority()).isEqualTo(90);
    assertThat(inbox.update(42L, null, null, true).dueDate()).isNull();
    assertThat(inbox.get(42L).subject().id()).isEqualTo("ORD-1");
  }

  @Test
  void onlyOpenTasksOfTheAppsProcesses() {
    when(task.getState()).thenReturn(UserTaskState.COMPLETED);
    assertThatThrownBy(() -> inbox.assign(42L, "Anna", false))
        .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    when(task.getBpmnProcessId()).thenReturn("someone-elses-process");
    assertThatThrownBy(() -> inbox.get(42L))
        .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
  }
}
