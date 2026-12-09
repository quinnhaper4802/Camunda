package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class CycleTimesTest {

  private static final OffsetDateTime T0 = OffsetDateTime.of(2026, 12, 9, 12, 0, 0, 0, ZoneOffset.UTC);

  @Test
  void percentilesByNearestRank() {
    List<Long> sorted = List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
    assertThat(CycleTimes.percentile(sorted, 50)).isEqualTo(5L);
    assertThat(CycleTimes.percentile(sorted, 90)).isEqualTo(9L);
    assertThat(CycleTimes.percentile(sorted, 95)).isEqualTo(10L);
    assertThat(CycleTimes.percentile(List.of(), 50)).isNull();
    var stats = CycleTimes.stats(sorted);
    assertThat(stats.maxMs()).isEqualTo(10L);
    assertThat(stats.avgMs()).isEqualTo(6L); // 5.5 rounded
  }

  @Test
  void distributionBuckets() {
    var buckets = CycleTimes.distribution(List.of(5_000L, 10_000L, 10_001L, 90_000L, 2 * 86_400_000L));
    assertThat(buckets).extracting(CycleTimes.Bucket::count).containsExactly(2, 1, 0, 1, 0, 0, 0, 1);
    assertThat(buckets.get(7).label()).isEqualTo("> 1 day");
  }

  @Test
  void theOutcomeIsTheEndEventThatEndedWithTheInstance() {
    ProcessInstance p = mock(ProcessInstance.class);
    when(p.getProcessInstanceKey()).thenReturn(1L);
    when(p.getEndDate()).thenReturn(T0.plusSeconds(60));
    // The fraud sub-process ended early, a recall event sub-process ended "not affected" earlier too
    ElementInstance subProcessEnd = end(1L, "End_FraudChecksDone", "End_FraudChecksDone", T0.plusSeconds(5));
    ElementInstance notAffected = end(1L, "End_NotAffected", "Not affected", T0.plusSeconds(30));
    ElementInstance completed = end(1L, "End_Completed", "Order completed", T0.plusSeconds(60).minusNanos(3_000_000));
    ElementInstance otherInstance = end(2L, "End_Completed", "Order completed", T0.plusSeconds(60));
    var outcomes = CycleTimes.outcomes(List.of(p), List.of(subProcessEnd, notAffected, completed, otherInstance));
    assertThat(outcomes).containsOnlyKeys(1L);
    assertThat(outcomes.get(1L).getElementId()).isEqualTo("End_Completed");
  }

  @Test
  void stepsByTotalTimeWithPercentiles() {
    ElementInstance a1 = step("Task_Approve", "Approve order", ElementInstanceType.USER_TASK, 300);
    ElementInstance a2 = step("Task_Approve", "Approve order", ElementInstanceType.USER_TASK, 100);
    ElementInstance s1 = step("Task_Ship", "Ship order", ElementInstanceType.SERVICE_TASK, 2);
    var steps = CycleTimes.steps(List.of(s1, a1, a2));
    assertThat(steps).extracting(CycleTimes.Step::elementId).containsExactly("Task_Approve", "Task_Ship");
    assertThat(steps.get(0).count()).isEqualTo(2);
    assertThat(steps.get(0).p50Ms()).isEqualTo(100_000L);
    assertThat(steps.get(0).maxMs()).isEqualTo(300_000L);
    assertThat(steps.get(0).totalMs()).isEqualTo(400_000L);
  }

  private static ElementInstance end(long instance, String id, String name, OffsetDateTime at) {
    ElementInstance e = mock(ElementInstance.class);
    when(e.getProcessInstanceKey()).thenReturn(instance);
    when(e.getElementId()).thenReturn(id);
    when(e.getElementName()).thenReturn(name);
    when(e.getEndDate()).thenReturn(at);
    return e;
  }

  private static ElementInstance step(String id, String name, ElementInstanceType type, long seconds) {
    ElementInstance e = mock(ElementInstance.class);
    when(e.getElementId()).thenReturn(id);
    when(e.getElementName()).thenReturn(name);
    when(e.getType()).thenReturn(type);
    when(e.getStartDate()).thenReturn(T0);
    when(e.getEndDate()).thenReturn(T0.plusSeconds(seconds));
    return e;
  }
}
