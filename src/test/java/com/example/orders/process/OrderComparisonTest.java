package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.OrderComparison.Row;
import com.example.orders.process.Timeline.Entry;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderComparisonTest {

  private static final Instant T = Instant.parse("2026-12-10T12:00:00Z");

  private static Entry step(String id, int second, long ms) {
    return new Entry("order-process", 1, 0, id, id + "!", id.startsWith("Call") ? "CALL_ACTIVITY" : "SERVICE_TASK", "COMPLETED",
        T.plusSeconds(second), T.plusSeconds(second).plusMillis(ms), ms, null);
  }

  private static List<Row> rows() {
    List<Entry> left = List.of(step("Register", 0, 100), step("Reserve", 1, 100), step("Approve", 2, 60_000), step("Pay", 62, 200), step("Call", 63, 9000));
    List<Entry> right = List.of(step("Register", 0, 100), step("Reserve", 1, 2100), step("Backorder", 4, 5000), step("Reserve", 9, 100), step("Pay", 10, 300));
    return OrderComparison.align(left, right, T, T);
  }

  @Test
  void stepsOfOneOrderStandWhereTheyHappened() {
    assertThat(rows()).extracting(r -> r.elementId() + r.times())
        .containsExactly("Register1", "Reserve1", "Backorder1", "Reserve2", "Approve1", "Pay1", "Call1");
    assertThat(rows()).filteredOn(r -> r.left() == null).extracting(Row::elementId).containsExactly("Backorder", "Reserve");
    assertThat(rows()).filteredOn(r -> r.right() == null).extracting(Row::elementId).containsExactly("Approve", "Call");
    assertThat(rows().get(5).left().afterMs()).isEqualTo(62_000);
    assertThat(rows().get(6).container()).isTrue();
  }

  @Test
  void onlyClearTimeDifferencesCount() {
    assertThat(OrderComparison.gaps(rows())).extracting(Row::elementId).containsExactly("Reserve");
  }

  @Test
  void anOrderWithoutStepsIsFine() {
    assertThat(OrderComparison.align(List.of(), List.of(step("Register", 0, 1)), T, T)).singleElement().extracting(Row::left).isNull();
  }
}
