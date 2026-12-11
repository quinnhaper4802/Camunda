package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.TaskTimes.Row;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class TaskTimesTest {

  private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");

  private static Instant ago(long minutes) {
    return NOW.minusSeconds(minutes * 60);
  }

  private static Row done(String kind, String who, long createdMinAgo, long tookMin, Long dueAfterMin) {
    Instant created = ago(createdMinAgo);
    return new Row(kind, kind.equals("UserTask_Approve") ? "Approve order" : "Call the customer", "order-process", who, created,
        created.plusSeconds(tookMin * 60), dueAfterMin == null ? null : created.plusSeconds(dueAfterMin * 60));
  }

  private static Row open(String kind, String who, long createdMinAgo, Long dueInMin) {
    return new Row(kind, null, "support-case", who, ago(createdMinAgo), null, dueInMin == null ? null : NOW.plusSeconds(dueInMin * 60));
  }

  @Test
  void percentilesAreNearestRank() {
    assertThat(TaskTimes.percentile(List.of(), 50)).isNull();
    assertThat(TaskTimes.percentile(List.of(7L), 90)).isEqualTo(7);
    assertThat(TaskTimes.percentile(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), 50)).isEqualTo(5);
    assertThat(TaskTimes.percentile(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), 90)).isEqualTo(9);
  }

  @Test
  void perKindAndPerPerson() {
    List<Row> done = List.of(
        done("UserTask_Approve", "ann", 600, 10, 60L),
        done("UserTask_Approve", "ann", 500, 30, 20L),   // finished after its due date
        done("UserTask_Approve", "bob", 400, 120, null),
        done("UserTask_Call", "bob", 300, 5, null));
    List<Row> open = List.of(
        open("UserTask_Approve", null, 90, -10L),          // nobody's, overdue
        open("UserTask_Approve", "ann", 30, 60L),
        open("UserTask_Inspect", "cy", 15, null));

    var r = TaskTimes.summarize(7, ago(7 * 1440), done, open, NOW, false);
    assertThat(r.completed()).isEqualTo(4);
    assertThat(r.open()).isEqualTo(3);
    assertThat(r.kinds()).extracting(TaskTimes.Kind::elementId).containsExactly("UserTask_Approve", "UserTask_Call", "UserTask_Inspect");
    var approve = r.kinds().get(0);
    assertThat(approve.name()).isEqualTo("Approve order");
    assertThat(approve.completed()).isEqualTo(3);
    assertThat(approve.typicalSeconds()).isEqualTo(30 * 60);
    assertThat(approve.slowSeconds()).isEqualTo(120 * 60);
    assertThat(approve.lateCompleted()).isEqualTo(1);
    assertThat(approve.open()).isEqualTo(2);
    assertThat(approve.unassigned()).isEqualTo(1);
    assertThat(approve.overdue()).isEqualTo(1);
    assertThat(approve.oldestOpenSeconds()).isEqualTo(90 * 60);
    var inspect = r.kinds().get(2);
    assertThat(inspect.name()).as("no name: the element id").isEqualTo("UserTask_Inspect");
    assertThat(inspect.typicalSeconds()).isNull();

    assertThat(r.people()).extracting(TaskTimes.Person::assignee).containsExactly("ann", "bob", "cy");
    var ann = r.people().get(0);
    assertThat(ann.completed()).isEqualTo(2);
    assertThat(ann.typicalSeconds()).isEqualTo(10 * 60);
    assertThat(ann.open()).isEqualTo(1);
    assertThat(ann.overdue()).isZero();
    assertThat(r.people().get(2).completed()).isZero();
    assertThat(r.people().get(2).typicalSeconds()).isNull();
  }
}
