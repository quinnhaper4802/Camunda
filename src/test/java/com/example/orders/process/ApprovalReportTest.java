package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.orders.order.OrderEntity;
import com.example.orders.process.ApprovalReport.Decision;
import com.example.orders.process.ApprovalReport.Report;
import io.camunda.client.api.search.response.UserTask;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApprovalReportTest {

  private static final Instant T = Instant.parse("2026-12-10T12:00:00Z");

  private static UserTask task(long instance, String assignee, int openedSec, int decidedSec, int dueSec) {
    UserTask t = mock(UserTask.class);
    when(t.getProcessInstanceKey()).thenReturn(instance);
    when(t.getAssignee()).thenReturn(assignee);
    when(t.getCreationDate()).thenReturn(T.plusSeconds(openedSec).atOffset(ZoneOffset.UTC));
    when(t.getCompletionDate()).thenReturn(T.plusSeconds(decidedSec).atOffset(ZoneOffset.UTC));
    when(t.getDueDate()).thenReturn(T.plusSeconds(dueSec).atOffset(ZoneOffset.UTC));
    return t;
  }

  private static OrderEntity order(String id, int amount, Instant escalatedAt) {
    OrderEntity o = mock(OrderEntity.class);
    when(o.getOrderId()).thenReturn(id);
    when(o.getAmount()).thenReturn(new BigDecimal(amount));
    when(o.getApprovalEscalatedAt()).thenReturn(escalatedAt);
    return o;
  }

  private static Report report() {
    List<UserTask> tasks = List.of(
        task(1, "bob", 100, 160, 400), task(1, "Anna", 0, 100, 400), // four eyes: the second one said no
        task(2, "anna ", 0, 10, 300), // yes
        task(3, null, 0, 500, 300), // late, after the hand-over
        task(4, "carol", 0, 20, 300)); // the variable is gone
    Map<Long, OrderEntity> orders = Map.of(1L, order("ORD-1", 20000, null), 2L, order("ORD-2", 1500, null),
        3L, order("ORD-3", 2000, T.plusSeconds(300)));
    return ApprovalReport.summary(T, T.plusSeconds(600), ApprovalReport.decisions(tasks, Map.of(1L, false, 2L, true, 3L, true), orders), 2, 1, 0, false);
  }

  @Test
  void theFirstOfTwoRoundsWasAYes() {
    Report r = report();
    assertThat(r.latest()).extracting(Decision::orderId).containsExactly("ORD-3", "ORD-1", "ORD-1", null, "ORD-2");
    assertThat(r.latest().get(1)).extracting(Decision::round, Decision::approver, Decision::approved).containsExactly(2, "bob", false);
    assertThat(r.latest().get(2)).extracting(Decision::round, Decision::approver, Decision::approved).containsExactly(1, "Anna", true);
    assertThat(r.fourEyes()).isEqualTo(1);
  }

  @Test
  void countsAndTimes() {
    Report r = report();
    assertThat(new int[] {r.decided(), r.approved(), r.rejected(), r.late(), r.handedOver()}).containsExactly(5, 3, 1, 1, 1);
    assertThat(r.medianMs()).isEqualTo(60_000);
    assertThat(r.slowest().get(0).orderId()).isEqualTo("ORD-3");
  }

  @Test
  void oneLinePerPersonWhateverTheCase() {
    var approvers = report().approvers();
    assertThat(approvers).extracting(ApprovalReport.Approver::decided).containsExactly(2, 1, 1, 1);
    assertThat(approvers.get(0).approver()).isEqualToIgnoringCase("anna");
    assertThat(approvers.get(0).approvedAmount()).isEqualByComparingTo("21500");
    assertThat(approvers.get(3).approver()).as("without a name, last").isNull();
  }

  @Test
  void nothingDecided() {
    Report r = ApprovalReport.summary(T, T, List.of(), 0, 0, 0, false);
    assertThat(r.medianMs()).isNull();
    assertThat(r.approvers()).isEmpty();
  }
}
