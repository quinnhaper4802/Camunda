package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.filter.ProcessInstanceFilter;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * How many instances of a process started, completed and were cancelled in each hour or day, and how
 * many were in progress at the end of it: does the process keep up, or does work pile up? Only the
 * totals of process instance searches are used (one per bucket and kind), no instance is read, so the
 * numbers are exact however many there are.
 */
@Service
public class Throughput {

  static final Duration CACHE_FOR = Duration.ofSeconds(15);

  /** DAY: the last 24 hours by the hour; WEEK, MONTH: the last 7 or 30 days by the day. */
  public enum Window { DAY, WEEK, MONTH }

  /** Instances started and ended in [from, to), and in progress at its end. The last one isn't over yet. */
  public record Bucket(Instant from, Instant to, long started, long completed, long cancelled, long runningAtEnd) {}

  public record Report(String processId, Window window, String zone, Instant at, List<Bucket> buckets, long started,
      long completed, long cancelled, long runningBefore, long runningNow) {}

  record Span(Instant from, Instant to) {}

  record Counts(long started, long completed, long cancelled) {}

  private final CamundaClient camunda;
  private final Map<String, Report> cache = new ConcurrentHashMap<>();
  private final ExecutorService pool = Executors.newFixedThreadPool(6, r -> {
    Thread t = new Thread(r, "throughput");
    t.setDaemon(true);
    return t;
  });

  public Throughput(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public Report report(String processId, Window window, ZoneId zone) {
    if (!OpsProcessService.PROCESSES.contains(processId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No process " + processId + " in this app.");
    }
    Instant now = Instant.now();
    cache.values().removeIf(r -> r.at().plus(CACHE_FOR).isBefore(now));
    String key = processId + "|" + window + "|" + zone;
    Report cached = cache.get(key);
    if (cached != null) {
      return cached;
    }
    CompletableFuture<Long> running = count(f -> f.processDefinitionId(processId).state(ProcessInstanceState.ACTIVE));
    List<Span> spans = spans(window, zone, now);
    List<CompletableFuture<Long>> started = new ArrayList<>();
    List<CompletableFuture<Long>> completed = new ArrayList<>();
    List<CompletableFuture<Long>> cancelled = new ArrayList<>();
    for (Span s : spans) {
      OffsetDateTime from = s.from().atOffset(ZoneOffset.UTC);
      OffsetDateTime to = s.to().atOffset(ZoneOffset.UTC);
      started.add(count(f -> f.processDefinitionId(processId).startDate(d -> d.gte(from).lt(to))));
      completed.add(count(f -> f.processDefinitionId(processId).state(ProcessInstanceState.COMPLETED)
          .endDate(d -> d.gte(from).lt(to))));
      cancelled.add(count(f -> f.processDefinitionId(processId).state(ProcessInstanceState.TERMINATED)
          .endDate(d -> d.gte(from).lt(to))));
    }
    List<Counts> counts = new ArrayList<>();
    for (int i = 0; i < spans.size(); i++) {
      counts.add(new Counts(started.get(i).join(), completed.get(i).join(), cancelled.get(i).join()));
    }
    Report report = report(processId, window, zone, now, spans, counts, running.join());
    cache.put(key, report);
    return report;
  }

  /**
   * Adds how many were in progress at the end of each bucket, going back from now: what is in progress
   * now, without those that started later, with those that ended later.
   */
  static Report report(String processId, Window window, ZoneId zone, Instant now, List<Span> spans,
      List<Counts> counts, long runningNow) {
    Bucket[] buckets = new Bucket[spans.size()];
    long running = runningNow;
    for (int i = spans.size() - 1; i >= 0; i--) {
      Counts c = counts.get(i);
      buckets[i] = new Bucket(spans.get(i).from(), spans.get(i).to(), c.started(), c.completed(), c.cancelled(),
          Math.max(0, running));
      running -= c.started() - c.completed() - c.cancelled();
    }
    return new Report(processId, window, zone.getId(), now, List.of(buckets),
        counts.stream().mapToLong(Counts::started).sum(), counts.stream().mapToLong(Counts::completed).sum(),
        counts.stream().mapToLong(Counts::cancelled).sum(), Math.max(0, running), runningNow);
  }

  /**
   * Whole hours or days in the caller's time zone, oldest first; the last one holds the present and ends
   * now. A day is 23 or 25 hours long when the clocks change.
   */
  static List<Span> spans(Window window, ZoneId zone, Instant now) {
    List<Instant> starts = new ArrayList<>();
    if (window == Window.DAY) {
      Instant hour = now.atZone(zone).truncatedTo(ChronoUnit.HOURS).toInstant();
      for (int i = 23; i >= 0; i--) {
        starts.add(hour.minus(Duration.ofHours(i)));
      }
    } else {
      LocalDate today = LocalDate.ofInstant(now, zone);
      for (int i = window == Window.WEEK ? 6 : 29; i >= 0; i--) {
        starts.add(today.minusDays(i).atStartOfDay(zone).toInstant());
      }
    }
    List<Span> spans = new ArrayList<>();
    for (int i = 0; i < starts.size(); i++) {
      spans.add(new Span(starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : now));
    }
    return spans;
  }

  private CompletableFuture<Long> count(Consumer<ProcessInstanceFilter> filter) {
    return CompletableFuture.supplyAsync(() -> {
      Long total = camunda.newProcessInstanceSearchRequest().filter(filter).page(p -> p.limit(1)).send().join()
          .page().totalItems();
      return total == null ? 0 : total;
    }, pool);
  }
}
