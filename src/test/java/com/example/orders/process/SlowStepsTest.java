package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** Which waits count as much longer than usual. */
class SlowStepsTest {

  private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

  private static SlowSteps.Active active(String elementId, long key, Duration age, boolean incident) {
    return new SlowSteps.Active("p", key, key * 10, elementId, elementId + " name", "SERVICE_TASK", NOW.minus(age), incident);
  }

  /** count runs of 1..count minutes, sorted. */
  private static SlowSteps.Baseline minutes(int count) {
    return new SlowSteps.Baseline(LongStream.rangeClosed(1, count).map(m -> m * 60_000).boxed().toList());
  }

  @Test
  void overTwiceTheNinetiethPercentileIsSlow() {
    // Ship: 10 runs of 1..10 min, p90 = 9 min, threshold 18 min
    var o = SlowSteps.evaluate(List.of(
        active("Ship", 1, Duration.ofMinutes(17), false),
        active("Ship", 2, Duration.ofMinutes(27), true),
        active("Ship", 3, Duration.ofMinutes(45), false)),
        Map.of(SlowSteps.key("p", "Ship"), minutes(10)), NOW, 2, false);
    assertThat(o.active()).isEqualTo(3);
    assertThat(o.slow()).isEqualTo(2);
    assertThat(o.waiting()).extracting(SlowSteps.Waiting::processInstanceKey).containsExactly(3L, 2L);
    assertThat(o.waiting().get(0).times()).isEqualTo(5.0);
    assertThat(o.waiting().get(1).incident()).isTrue();
    var g = o.groups().get(0);
    assertThat(g.p90Ms()).isEqualTo(9 * 60_000L);
    assertThat(g.p50Ms()).isEqualTo(5 * 60_000L);
    assertThat(g.thresholdMs()).isEqualTo(18 * 60_000L);
    assertThat(g.slow()).isEqualTo(2);
    assertThat(g.incidents()).isEqualTo(1);
    assertThat(g.oldestSince()).isEqualTo(NOW.minus(Duration.ofMinutes(45)));
  }

  @Test
  void quickStepsNeedAtLeastAMinuteAndFewRunsGiveNoBaseline() {
    var quick = new SlowSteps.Baseline(List.of(100L, 200L, 300L, 400L, 500L));
    var o = SlowSteps.evaluate(List.of(
        active("Quick", 1, Duration.ofSeconds(50), false),
        active("Quick", 2, Duration.ofSeconds(70), false),
        active("New", 3, Duration.ofDays(3), false),
        active("Never", 4, Duration.ofDays(3), false)),
        Map.of(SlowSteps.key("p", "Quick"), quick, SlowSteps.key("p", "New"), minutes(4)), NOW, 3, false);
    assertThat(o.waiting()).extracting(SlowSteps.Waiting::processInstanceKey).containsExactly(2L);
    assertThat(o.withoutBaseline()).isEqualTo(2);
    assertThat(o.groups()).extracting(SlowSteps.Group::elementId).containsExactly("Quick", "Never", "New");
    assertThat(o.groups().get(2).measured()).isEqualTo(4);
    assertThat(o.groups().get(2).thresholdMs()).isNull();
  }

  @Test
  void theListIsCappedButTheCountIsNot() {
    var many = LongStream.rangeClosed(1, 80).mapToObj(k -> active("Ship", k, Duration.ofHours(k), false)).toList();
    var o = SlowSteps.evaluate(many, Map.of(SlowSteps.key("p", "Ship"), minutes(10)), NOW, 2, false);
    assertThat(o.slow()).isEqualTo(80);
    assertThat(o.waiting()).hasSize(SlowSteps.MAX_LISTED);
    assertThat(o.waiting().get(0).processInstanceKey()).isEqualTo(80L);
  }
}
