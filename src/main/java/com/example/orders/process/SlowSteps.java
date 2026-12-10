package com.example.orders.process;

import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.response.ElementInstance;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/**
 * Instances waiting in a step much longer than that step usually takes. "Usually" is the step's own
 * history: the 90th percentile of how long the step took in the instances that completed it in the
 * last 30 days (Camunda's element instance search). A step without at least {@value #MIN_MEASURED}
 * completed runs has no baseline and is only counted.
 */
@Service
public class SlowSteps {

  static final int ACTIVE_LIMIT = 10_000;
  static final int BASELINE_SAMPLE = 500;
  static final int MIN_MEASURED = 5;
  static final Duration BASELINE_WINDOW = Duration.ofDays(30);
  /** Waits shorter than this never count, however quick the step usually is. */
  static final Duration MIN_WAIT = Duration.ofMinutes(1);
  static final int MAX_LISTED = 50;
  static final Duration CACHE_FOR = Duration.ofSeconds(15);

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final Map<Double, Overview> cache = new ConcurrentHashMap<>();
  private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
    Thread t = new Thread(r, "slow-steps");
    t.setDaemon(true);
    return t;
  });

  public SlowSteps(CamundaClient camunda, OrderRepository orders) {
    this.camunda = camunda;
    this.orders = orders;
  }

  /** One active element instance, as the search gives it. */
  record Active(String processId, long processInstanceKey, long elementInstanceKey, String elementId, String name,
      String type, Instant since, boolean incident) {}

  /** How long a step took when it completed: sorted durations in ms. */
  record Baseline(List<Long> sortedMs) {
    Long p50() {
      return sortedMs.size() < MIN_MEASURED ? null : CycleTimes.percentile(sortedMs, 50);
    }

    Long p90() {
      return sortedMs.size() < MIN_MEASURED ? null : CycleTimes.percentile(sortedMs, 90);
    }
  }

  public record Group(String processId, String elementId, String name, String type, int active, int slow,
      int incidents, int measured, Long p50Ms, Long p90Ms, Long thresholdMs, Instant oldestSince) {}

  public record Waiting(String processId, long processInstanceKey, long elementInstanceKey, String elementId,
      String name, String type, Instant since, long ageMs, long p90Ms, double times, boolean incident,
      String subjectType, String subjectId, boolean inApp) {}

  public record Overview(Instant at, double factor, long minWaitMs, int active, int slow, int withoutBaseline,
      List<Group> groups, List<Waiting> waiting, boolean truncated) {}

  public Overview overview(double factor) {
    Overview cached = cache.get(factor);
    if (cached != null && cached.at().plus(CACHE_FOR).isAfter(Instant.now())) {
      return cached;
    }
    Instant now = Instant.now();
    List<CompletableFuture<List<ElementInstance>>> searches = CycleTimes.STEP_TYPES.stream().map(type -> async(
        () -> camunda.newElementInstanceSearchRequest()
            .filter(f -> f.type(type).state(ElementInstanceState.ACTIVE))
            .page(p -> p.limit(ACTIVE_LIMIT))
            .send().join().items())).toList();
    List<Active> active = new ArrayList<>();
    boolean truncated = false;
    for (CompletableFuture<List<ElementInstance>> search : searches) {
      List<ElementInstance> items = search.join();
      truncated |= items.size() >= ACTIVE_LIMIT;
      items.stream().filter(e -> e.getStartDate() != null).forEach(e -> active.add(new Active(
          e.getProcessDefinitionId(), e.getProcessInstanceKey(), e.getElementInstanceKey(), e.getElementId(),
          e.getElementName(), String.valueOf(e.getType()), instant(e.getStartDate()), Boolean.TRUE.equals(e.getIncident()))));
    }

    Map<String, CompletableFuture<Baseline>> baselineF = new LinkedHashMap<>();
    Instant from = now.minus(BASELINE_WINDOW);
    for (Active a : active) {
      baselineF.computeIfAbsent(key(a.processId(), a.elementId()), k -> async(() -> new Baseline(
          camunda.newElementInstanceSearchRequest()
              .filter(f -> f.processDefinitionId(a.processId()).elementId(a.elementId())
                  .state(ElementInstanceState.COMPLETED).endDate(d -> d.gte(OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC))))
              .sort(s -> s.endDate().desc())
              .page(p -> p.limit(BASELINE_SAMPLE))
              .send().join().items().stream()
              .filter(e -> e.getStartDate() != null && e.getEndDate() != null)
              .map(e -> Duration.between(e.getStartDate(), e.getEndDate()).toMillis())
              .sorted().toList())));
    }
    Map<String, Baseline> baselines = new HashMap<>();
    baselineF.forEach((k, f) -> baselines.put(k, f.join()));

    Overview overview = evaluate(active, baselines, now, factor, truncated);
    overview = withSubjects(overview);
    cache.put(factor, overview);
    return overview;
  }

  /** Groups the active steps, and picks the waits over factor x the step's 90th percentile (at least a minute). */
  static Overview evaluate(List<Active> active, Map<String, Baseline> baselines, Instant now, double factor,
      boolean truncated) {
    Map<String, List<Active>> byStep = new LinkedHashMap<>();
    active.forEach(a -> byStep.computeIfAbsent(key(a.processId(), a.elementId()), k -> new ArrayList<>()).add(a));
    List<Group> groups = new ArrayList<>();
    List<Waiting> slow = new ArrayList<>();
    int withoutBaseline = 0;
    for (List<Active> step : byStep.values()) {
      Active first = step.get(0);
      Baseline b = baselines.getOrDefault(key(first.processId(), first.elementId()), new Baseline(List.of()));
      Long p90 = b.p90();
      Long threshold = p90 == null ? null : Math.max(MIN_WAIT.toMillis(), Math.round(p90 * factor));
      int slowHere = 0;
      for (Active a : step) {
        long age = Duration.between(a.since(), now).toMillis();
        if (threshold != null && age > threshold) {
          slowHere++;
          slow.add(new Waiting(a.processId(), a.processInstanceKey(), a.elementInstanceKey(), a.elementId(),
              a.name(), a.type(), a.since(), age, p90, Math.round(age * 10.0 / Math.max(1, p90)) / 10.0,
              a.incident(), null, null, false));
        }
      }
      if (threshold == null) {
        withoutBaseline += step.size();
      }
      groups.add(new Group(first.processId(), first.elementId(), first.name(), first.type(), step.size(), slowHere,
          (int) step.stream().filter(Active::incident).count(), b.sortedMs().size(), b.p50(), p90, threshold,
          step.stream().map(Active::since).min(Comparator.naturalOrder()).orElse(null)));
    }
    groups.sort(Comparator.comparingInt(Group::slow).reversed().thenComparing(Comparator.comparingInt(Group::active).reversed())
        .thenComparing(Group::processId).thenComparing(Group::elementId));
    slow.sort(Comparator.comparingDouble(Waiting::times).reversed().thenComparing(Waiting::since));
    return new Overview(now, factor, MIN_WAIT.toMillis(), active.size(), slow.size(), withoutBaseline, groups,
        slow.subList(0, Math.min(MAX_LISTED, slow.size())), truncated);
  }

  /** Which order, return, case... each listed wait belongs to. */
  private Overview withSubjects(Overview o) {
    if (o.waiting().isEmpty()) {
      return o;
    }
    List<Long> keys = o.waiting().stream().map(Waiting::processInstanceKey).distinct().toList();
    List<String> names = new ArrayList<>(InstanceFinder.SUBJECT_TYPE.keySet());
    Map<Long, Map<String, String>> ids = new HashMap<>();
    camunda.newVariableSearchRequest()
        .filter(f -> f.processInstanceKey(k -> k.in(keys)).name(n -> n.in(names)))
        .page(p -> p.limit(Math.min(10_000, keys.size() * names.size())))
        .send().join().items()
        .forEach(v -> {
          Map<String, String> m = ids.computeIfAbsent(v.getProcessInstanceKey(), k -> new HashMap<>());
          if (v.getScopeKey().equals(v.getProcessInstanceKey()) || !m.containsKey(v.getName())) {
            m.put(v.getName(), InstanceFinder.unquote(v.getValue()));
          }
        });
    // An instance can name an order this app doesn't have (one from an earlier database): no link for those
    List<String> orderIds = ids.values().stream().map(m -> m.get("orderId")).filter(Objects::nonNull).distinct().toList();
    Set<String> known = new HashSet<>();
    orders.findAllById(orderIds).forEach(e -> known.add(e.getOrderId()));
    List<Waiting> waiting = o.waiting().stream().map(w -> {
      Map<String, String> m = ids.getOrDefault(w.processInstanceKey(), Map.of());
      String var = InstanceFinder.subjectVariable(w.processId(), m);
      if (var == null) {
        return w;
      }
      String type = InstanceFinder.SUBJECT_TYPE.get(var);
      return new Waiting(w.processId(), w.processInstanceKey(), w.elementInstanceKey(), w.elementId(),
          w.name(), w.type(), w.since(), w.ageMs(), w.p90Ms(), w.times(), w.incident(), type, m.get(var),
          !"ORDER".equals(type) || known.contains(m.get(var)));
    }).toList();
    return new Overview(o.at(), o.factor(), o.minWaitMs(), o.active(), o.slow(), o.withoutBaseline(), o.groups(),
        waiting, o.truncated());
  }

  private <T> CompletableFuture<T> async(Supplier<T> supplier) {
    return CompletableFuture.supplyAsync(supplier, pool);
  }

  static String key(String processId, String elementId) {
    return processId + "|" + elementId;
  }

  private static Instant instant(OffsetDateTime time) {
    return time == null ? null : time.toInstant();
  }
}
