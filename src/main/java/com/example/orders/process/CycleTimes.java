package com.example.orders.process;

import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.SearchResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * How long a process takes: the instances that completed in a time window (percentiles, a distribution,
 * the slowest, by outcome = the end event they reached), how the running instances compare, and which
 * steps the time goes to, from Camunda's process instance and element instance search.
 */
@Service
public class CycleTimes {

  /** Completed instances read per window; more are counted, not measured. */
  static final int SAMPLE = 5000;
  /** Step instances read per type, in the period the measured instances cover. */
  static final int STEP_SAMPLE = 10_000;
  static final int MAX_END_EVENTS = 10_000;
  static final Duration CACHE_FOR = Duration.ofSeconds(15);

  /** Steps where an instance spends time (the others take no time or contain other steps). */
  static final List<ElementInstanceType> STEP_TYPES = List.of(
      ElementInstanceType.SERVICE_TASK, ElementInstanceType.USER_TASK, ElementInstanceType.RECEIVE_TASK,
      ElementInstanceType.SEND_TASK, ElementInstanceType.BUSINESS_RULE_TASK, ElementInstanceType.INTERMEDIATE_CATCH_EVENT);

  /** Upper bounds of the distribution's buckets, in seconds (the last bucket is open). */
  static final long[] BUCKETS = {10, 30, 60, 5 * 60, 15 * 60, 60 * 60, 24 * 60 * 60};

  public enum Window {
    DAY(Duration.ofDays(1)), WEEK(Duration.ofDays(7)), MONTH(Duration.ofDays(30));

    final Duration length;

    Window(Duration length) {
      this.length = length;
    }
  }

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final Map<String, Report> cache = new ConcurrentHashMap<>();
  private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
    Thread t = new Thread(r, "cycle-times");
    t.setDaemon(true);
    return t;
  });

  public CycleTimes(CamundaClient camunda, OrderRepository orders) {
    this.camunda = camunda;
    this.orders = orders;
  }

  public record Stats(int measured, Long p50Ms, Long p90Ms, Long p95Ms, Long maxMs, Long avgMs) {}

  public record Bucket(String label, long upToSeconds, int count) {}

  public record Outcome(String endEvent, String name, int count, Long p50Ms, Long p90Ms) {}

  public record Instance(long processInstanceKey, String orderId, Instant startedAt, Instant endedAt, long durationMs,
      String outcome) {}

  public record Step(String elementId, String name, String type, int count, Long p50Ms, Long p90Ms, Long maxMs,
      long totalMs) {}

  /**
   * {@code completed}: how many completed in the window (all of them); {@code stats} etc. measure the latest
   * {@link #SAMPLE}. {@code runningOverP90}: running instances already older than the window's 90th percentile.
   */
  public record Report(String processId, Window window, Instant since, Instant at, long completed, long terminated,
      Stats stats, List<Bucket> distribution, List<Outcome> outcomes, List<Instance> slowest, long running,
      long runningOverP90, List<Instance> oldestRunning, List<Step> steps, Integer targetMinutes, Integer withinTarget,
      boolean instancesTruncated, boolean stepsTruncated) {}

  public Report report(String processId, Window window, Integer targetMinutes) {
    if (!OpsProcessService.PROCESSES.contains(processId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No process " + processId + " in this app.");
    }
    String cacheKey = processId + "|" + window + "|" + targetMinutes;
    Report cached = cache.get(cacheKey);
    if (cached != null && cached.at().plus(CACHE_FOR).isAfter(Instant.now())) {
      return cached;
    }
    Instant now = Instant.now();
    Instant since = now.minus(window.length);
    OffsetDateTime from = since.atOffset(ZoneOffset.UTC);

    CompletableFuture<SearchResponse<ProcessInstance>> completedF = async(() -> camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).state(ProcessInstanceState.COMPLETED).endDate(d -> d.gte(from)))
        .sort(s -> s.endDate().desc())
        .page(p -> p.limit(SAMPLE))
        .send().join());
    CompletableFuture<Long> terminatedF = async(() -> total(camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).state(ProcessInstanceState.TERMINATED).endDate(d -> d.gte(from)))
        .page(p -> p.limit(1)).send().join()));
    CompletableFuture<SearchResponse<ProcessInstance>> runningF = async(() -> camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).state(ProcessInstanceState.ACTIVE))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(5))
        .send().join());
    SearchResponse<ProcessInstance> completedResponse = completedF.join();
    List<ProcessInstance> completed = completedResponse.items();
    // Steps and end events are read for the same period as the instances: when only the latest instances are
    // measured, from the oldest end among them
    OffsetDateTime stepsFrom = completed.size() >= SAMPLE && completed.get(completed.size() - 1).getEndDate() != null
        ? completed.get(completed.size() - 1).getEndDate() : from;
    CompletableFuture<List<ElementInstance>> endsF = async(() -> camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).type(ElementInstanceType.END_EVENT).endDate(d -> d.gte(stepsFrom)))
        .page(p -> p.limit(MAX_END_EVENTS))
        .send().join().items());
    List<CompletableFuture<List<ElementInstance>>> stepsF = STEP_TYPES.stream().map(type -> async(
        () -> camunda.newElementInstanceSearchRequest()
            .filter(f -> f.processDefinitionId(processId).type(type).state(ElementInstanceState.COMPLETED)
                .endDate(d -> d.gte(stepsFrom)))
            .sort(s -> s.endDate().desc())
            .page(p -> p.limit(STEP_SAMPLE))
            .send().join().items())).toList();
    Map<Long, ElementInstance> outcomeOf = outcomes(completed, endsF.join());

    List<Instance> measured = new ArrayList<>();
    for (ProcessInstance p : completed) {
      Instant start = instant(p.getStartDate());
      Instant end = instant(p.getEndDate());
      if (start == null || end == null) {
        continue;
      }
      ElementInstance endEvent = outcomeOf.get(p.getProcessInstanceKey());
      measured.add(new Instance(p.getProcessInstanceKey(), null, start, end, Duration.between(start, end).toMillis(),
          endEvent == null ? null : name(endEvent)));
    }
    List<Long> durations = measured.stream().map(Instance::durationMs).sorted().toList();
    Stats stats = stats(durations);

    Map<String, List<Long>> byOutcome = new LinkedHashMap<>();
    Map<String, String> outcomeIds = new HashMap<>();
    measured.forEach(i -> byOutcome.computeIfAbsent(i.outcome() == null ? "?" : i.outcome(), k -> new ArrayList<>()).add(i.durationMs()));
    outcomeOf.values().forEach(e -> outcomeIds.putIfAbsent(name(e), e.getElementId()));
    List<Outcome> outcomes = byOutcome.entrySet().stream().map(e -> {
      List<Long> sorted = e.getValue().stream().sorted().toList();
      return new Outcome(outcomeIds.get(e.getKey()), e.getKey(), sorted.size(), percentile(sorted, 50), percentile(sorted, 90));
    }).sorted(Comparator.comparingInt(Outcome::count).reversed()).toList();

    List<Instance> slowest = measured.stream().sorted(Comparator.comparingLong(Instance::durationMs).reversed())
        .limit(5).map(this::withOrder).toList();

    SearchResponse<ProcessInstance> runningResponse = runningF.join();
    List<Instance> oldestRunning = runningResponse.items().stream().map(p -> {
      Instant start = instant(p.getStartDate());
      return withOrder(new Instance(p.getProcessInstanceKey(), null, start, null,
          start == null ? 0 : Duration.between(start, now).toMillis(), null));
    }).toList();
    long runningOverP90 = stats.p90Ms() == null ? 0 : total(camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).state(ProcessInstanceState.ACTIVE)
            .startDate(d -> d.lt(now.minusMillis(stats.p90Ms()).atOffset(ZoneOffset.UTC))))
        .page(p -> p.limit(1)).send().join());

    Integer withinTarget = targetMinutes == null ? null
        : (int) durations.stream().filter(d -> d <= targetMinutes * 60_000L).count();

    List<ElementInstance> stepInstances = new ArrayList<>();
    boolean stepsTruncated = false;
    for (CompletableFuture<List<ElementInstance>> f : stepsF) {
      List<ElementInstance> items = f.join();
      stepsTruncated |= items.size() >= STEP_SAMPLE;
      stepInstances.addAll(items);
    }
    Report report = new Report(processId, window, since, now, total(completedResponse), terminatedF.join(), stats,
        distribution(durations), outcomes, slowest, total(runningResponse), runningOverP90, oldestRunning,
        steps(stepInstances), targetMinutes, withinTarget, completed.size() >= SAMPLE, stepsTruncated);
    cache.put(cacheKey, report);
    return report;
  }

  /**
   * The end event each instance finished at: the one that ended when the instance ended (end events of
   * sub-processes and event sub-processes end earlier, or in instances that went on).
   */
  static Map<Long, ElementInstance> outcomes(List<ProcessInstance> instances, List<ElementInstance> endEvents) {
    Map<Long, Instant> endOf = new HashMap<>();
    instances.forEach(p -> {
      if (p.getEndDate() != null) {
        endOf.put(p.getProcessInstanceKey(), p.getEndDate().toInstant());
      }
    });
    Map<Long, ElementInstance> result = new HashMap<>();
    for (ElementInstance e : endEvents) {
      Instant instanceEnd = endOf.get(e.getProcessInstanceKey());
      Instant eventEnd = instant(e.getEndDate());
      if (instanceEnd == null || eventEnd == null || eventEnd.isAfter(instanceEnd)
          || Duration.between(eventEnd, instanceEnd).toMillis() > 2000) {
        continue;
      }
      result.merge(e.getProcessInstanceKey(), e, (a, b) -> instant(b.getEndDate()).isAfter(instant(a.getEndDate())) ? b : a);
    }
    return result;
  }

  static List<Step> steps(List<ElementInstance> instances) {
    Map<String, List<Long>> durations = new LinkedHashMap<>();
    Map<String, ElementInstance> first = new HashMap<>();
    for (ElementInstance e : instances) {
      Instant start = instant(e.getStartDate());
      Instant end = instant(e.getEndDate());
      if (start == null || end == null) {
        continue;
      }
      durations.computeIfAbsent(e.getElementId(), k -> new ArrayList<>()).add(Duration.between(start, end).toMillis());
      first.putIfAbsent(e.getElementId(), e);
    }
    return durations.entrySet().stream().map(entry -> {
      List<Long> sorted = entry.getValue().stream().sorted().toList();
      ElementInstance e = first.get(entry.getKey());
      return new Step(entry.getKey(), name(e), String.valueOf(e.getType()), sorted.size(), percentile(sorted, 50),
          percentile(sorted, 90), sorted.get(sorted.size() - 1), sorted.stream().mapToLong(Long::longValue).sum());
    }).sorted(Comparator.comparingLong(Step::totalMs).reversed()).limit(12).toList();
  }

  static Stats stats(List<Long> sorted) {
    if (sorted.isEmpty()) {
      return new Stats(0, null, null, null, null, null);
    }
    return new Stats(sorted.size(), percentile(sorted, 50), percentile(sorted, 90), percentile(sorted, 95),
        sorted.get(sorted.size() - 1), Math.round(sorted.stream().mapToLong(Long::longValue).average().orElse(0)));
  }

  /** Nearest-rank percentile of a sorted list. */
  static Long percentile(List<Long> sorted, int p) {
    if (sorted.isEmpty()) {
      return null;
    }
    int rank = (int) Math.ceil(p / 100.0 * sorted.size());
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
  }

  static List<Bucket> distribution(List<Long> durations) {
    int[] counts = new int[BUCKETS.length + 1];
    for (long d : durations) {
      int i = 0;
      while (i < BUCKETS.length && d > BUCKETS[i] * 1000) {
        i++;
      }
      counts[i]++;
    }
    String[] labels = {"≤ 10 s", "≤ 30 s", "≤ 1 min", "≤ 5 min", "≤ 15 min", "≤ 1 h", "≤ 1 day", "> 1 day"};
    List<Bucket> result = new ArrayList<>();
    for (int i = 0; i < counts.length; i++) {
      result.add(new Bucket(labels[i], i < BUCKETS.length ? BUCKETS[i] : -1, counts[i]));
    }
    return result;
  }

  private Instance withOrder(Instance i) {
    String orderId = orders.findOrderIdByProcessInstanceKey(i.processInstanceKey()).orElse(null);
    return orderId == null ? i : new Instance(i.processInstanceKey(), orderId, i.startedAt(), i.endedAt(), i.durationMs(),
        i.outcome());
  }

  private <T> CompletableFuture<T> async(java.util.function.Supplier<T> supplier) {
    return CompletableFuture.supplyAsync(supplier, pool);
  }

  private static String name(ElementInstance e) {
    return e.getElementName() == null || e.getElementName().isBlank() ? e.getElementId() : e.getElementName();
  }

  private static long total(SearchResponse<?> response) {
    return response.page() == null || response.page().totalItems() == null ? 0 : response.page().totalItems();
  }

  private static Instant instant(OffsetDateTime time) {
    return time == null ? null : time.toInstant();
  }
}
