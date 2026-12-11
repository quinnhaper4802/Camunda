package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.Throughput.Bucket;
import com.example.orders.process.Throughput.Counts;
import com.example.orders.process.Throughput.Report;
import com.example.orders.process.Throughput.Span;
import com.example.orders.process.Throughput.Window;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class ThroughputTest {

  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

  @Test
  void hoursAndDaysAreWholeInTheCallersTimeZoneAndTheLastEndsNow() {
    Instant now = Instant.parse("2026-12-11T01:30:00Z"); // still December 10 in New York
    List<Span> week = Throughput.spans(Window.WEEK, NEW_YORK, now);
    assertThat(week).hasSize(7);
    assertThat(week.get(0).from()).isEqualTo("2026-12-04T05:00:00Z");
    assertThat(week.get(6)).isEqualTo(new Span(Instant.parse("2026-12-10T05:00:00Z"), now));

    List<Span> day = Throughput.spans(Window.DAY, ZoneId.of("Asia/Kolkata"), now); // hours start at :30 UTC there
    assertThat(day).hasSize(24);
    assertThat(day.get(23)).isEqualTo(new Span(now, now));
    assertThat(day.get(22).from()).isEqualTo("2026-12-11T00:30:00Z");

    assertThat(Throughput.spans(Window.MONTH, NEW_YORK, now)).hasSize(30);
    for (int i = 1; i < week.size(); i++) {
      assertThat(week.get(i).from()).isEqualTo(week.get(i - 1).to());
    }
  }

  @Test
  void aDayIsLongerWhenTheClocksGoBack() {
    List<Span> week = Throughput.spans(Window.WEEK, NEW_YORK, Instant.parse("2026-11-03T12:00:00Z"));
    Span change = week.stream().filter(s -> s.from().equals(Instant.parse("2026-11-01T04:00:00Z"))).findFirst().orElseThrow();
    assertThat(Duration.between(change.from(), change.to())).isEqualTo(Duration.ofHours(25));
  }

  @Test
  void whatWasInProgressIsWorkedOutBackFromNow() {
    Instant now = Instant.parse("2026-12-11T01:30:00Z");
    List<Span> spans = Throughput.spans(Window.WEEK, NEW_YORK, now).subList(4, 7);
    Report r = Throughput.report("order-process", Window.WEEK, NEW_YORK, now, spans,
        List.of(new Counts(10, 4, 1), new Counts(0, 3, 0), new Counts(5, 2, 2)), 8);
    // before: 5 running; +10-5 = 10; -3 = 7; +5-4 = 8 now
    assertThat(r.runningBefore()).isEqualTo(5);
    assertThat(r.buckets()).extracting(Bucket::runningAtEnd).containsExactly(10L, 7L, 8L);
    assertThat(r.started()).isEqualTo(15);
    assertThat(r.completed()).isEqualTo(9);
    assertThat(r.cancelled()).isEqualTo(3);
  }
}
