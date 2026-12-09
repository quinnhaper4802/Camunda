package com.example.orders.process;

import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.JobState;
import io.camunda.client.api.search.response.Job;
import io.camunda.client.api.search.response.SearchResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;

/**
 * What the job workers are doing, per job type: jobs being worked on, waiting, failed with retries
 * left, out of retries (an incident), BPMN errors thrown and jobs completed, from Camunda's job
 * search. The job types come from the app's own BPMN files (service tasks, task and execution
 * listeners, connectors), plus any type the search turns up.
 */
@Service
public class JobMonitor {

  /** Open and failed jobs, and BPMN errors, are read in one search each, up to this many. */
  static final int MAX_JOBS = 1000;
  static final Duration CACHE_FOR = Duration.ofSeconds(5);
  private static final Pattern PROCESS = Pattern.compile("<bpmn:process id=\"([^\"]+)\"");
  private static final Pattern TYPE = Pattern.compile(
      "<zeebe:(taskDefinition|taskListener|executionListener)\\b[^>]*?\\btype=\"([^\"=][^\"]*)\"");

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final Map<String, Declared> declared;
  private final AtomicReference<Overview> cached = new AtomicReference<>();
  /** Child instance -> its parent (0 for none): a job of the shipping process belongs to the order that called it. */
  private final Map<Long, Long> parents = new java.util.concurrent.ConcurrentHashMap<>();

  public JobMonitor(CamundaClient camunda, OrderRepository orders) throws IOException {
    this.camunda = camunda;
    this.orders = orders;
    this.declared = declaredTypes(new PathMatchingResourcePatternResolver().getResources("classpath*:camunda/*.bpmn"));
  }

  /** Where a job type is used in the BPMN: as a task, a task listener or an execution listener. */
  public record Declared(String kind, Set<String> processes) {}

  public record TypeView(String type, String kind, boolean connector, Set<String> processes,
      int inProgress, int waiting, int retrying, int outOfRetries, int errorsThrown, String topErrorCode,
      long completed, boolean completedMore, String lastWorker, Instant lastCompletedAt, String health) {}

  public record Failure(long jobKey, String type, String processId, String elementId, long processInstanceKey,
      String orderId, int retries, String errorMessage, String worker) {}

  public record Overview(Instant at, List<TypeView> types, List<Failure> outOfRetries, int inProgress, int retrying,
      int incidents, int errorsThrown, long completed, boolean truncated) {}

  public record JobView(long jobKey, String state, String kind, String worker, Integer retries, String errorCode,
      String errorMessage, Instant endTime, Instant deadline, String processId, String elementId,
      long processInstanceKey, String orderId) {}

  public record TypeDetail(String type, Declared declared, List<JobView> jobs) {}

  public Overview overview() {
    Overview last = cached.get();
    if (last != null && last.at().isAfter(Instant.now().minus(CACHE_FOR))) {
      return last;
    }
    Overview fresh = load();
    cached.set(fresh);
    return fresh;
  }

  private Overview load() {
    Instant now = Instant.now();
    CompletableFuture<SearchResponse<Job>> openSearch = camunda.newJobSearchRequest()
        .filter(f -> f.state(s -> s.in(JobState.CREATED, JobState.FAILED, JobState.RETRIES_UPDATED, JobState.TIMED_OUT)))
        .sort(s -> s.jobKey().desc())
        .page(p -> p.limit(MAX_JOBS))
        .send().toCompletableFuture();
    CompletableFuture<SearchResponse<Job>> errorSearch = camunda.newJobSearchRequest()
        .filter(f -> f.state(JobState.ERROR_THROWN))
        .sort(s -> s.jobKey().desc())
        .page(p -> p.limit(MAX_JOBS))
        .send().toCompletableFuture();
    List<Job> open = openSearch.join().items();
    List<Job> errors = errorSearch.join().items();

    Set<String> types = new TreeSet<>(declared.keySet());
    open.forEach(j -> types.add(j.getType()));
    errors.forEach(j -> types.add(j.getType()));

    // The newest completed job of each type: how many there are, and who did the last one
    Map<String, CompletableFuture<SearchResponse<Job>>> done = new LinkedHashMap<>();
    for (String type : types) {
      done.put(type, camunda.newJobSearchRequest()
          .filter(f -> f.type(type).state(JobState.COMPLETED))
          .sort(s -> s.jobKey().desc())
          .page(p -> p.limit(1))
          .send().toCompletableFuture());
    }

    Map<String, List<Job>> openByType = open.stream().collect(Collectors.groupingBy(Job::getType));
    Map<String, List<Job>> errorsByType = errors.stream().collect(Collectors.groupingBy(Job::getType));
    List<TypeView> views = new ArrayList<>();
    for (String type : types) {
      List<Job> o = openByType.getOrDefault(type, List.of());
      int inProgress = 0;
      int waiting = 0;
      int retrying = 0;
      int outOfRetries = 0;
      for (Job j : o) {
        if (j.getState() == JobState.FAILED) {
          if (retries(j) > 0) {
            retrying++;
          } else {
            outOfRetries++;
          }
        } else if (j.getState() == JobState.CREATED && j.getWorker() != null && !j.getWorker().isBlank()
            && j.getDeadline() != null && j.getDeadline().toInstant().isAfter(now)) {
          inProgress++;
        } else {
          waiting++;
        }
      }
      List<Job> e = errorsByType.getOrDefault(type, List.of());
      String topCode = e.stream()
          .collect(Collectors.groupingBy(j -> j.getErrorCode() == null ? "" : j.getErrorCode(), Collectors.counting()))
          .entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).filter(c -> !c.isBlank())
          .orElse(null);
      SearchResponse<Job> d = done.get(type).join();
      Job latest = d.items().isEmpty() ? null : d.items().get(0);
      long completed = d.page().totalItems() == null ? 0 : d.page().totalItems();
      Declared decl = declared.get(type);
      views.add(new TypeView(type, decl == null ? kindOf(o, e, latest) : decl.kind(), type.startsWith("io.camunda"),
          decl == null ? Set.of() : decl.processes(), inProgress, waiting, retrying, outOfRetries, e.size(), topCode,
          completed, Boolean.TRUE.equals(d.page().hasMoreTotalItems()),
          latest == null ? null : latest.getWorker(), latest == null ? null : instant(latest.getEndTime()),
          health(outOfRetries, retrying, waiting, completed + e.size() + o.size())));
    }
    views.sort(Comparator.comparingInt(JobMonitor::severity).thenComparing(TypeView::type));

    List<Job> failedHard = open.stream().filter(j -> j.getState() == JobState.FAILED && retries(j) == 0).limit(20).toList();
    Map<Long, String> orderIds = orderIds(failedHard, Job::getProcessInstanceKey);
    List<Failure> failures = failedHard.stream()
        .map(j -> new Failure(j.getJobKey(), j.getType(), j.getProcessDefinitionId(), j.getElementId(),
            j.getProcessInstanceKey(), orderIds.get(j.getProcessInstanceKey()), retries(j), j.getErrorMessage(), j.getWorker()))
        .toList();
    return new Overview(now, views, failures,
        views.stream().mapToInt(TypeView::inProgress).sum(),
        views.stream().mapToInt(TypeView::retrying).sum(),
        views.stream().mapToInt(TypeView::outOfRetries).sum(),
        views.stream().mapToInt(TypeView::errorsThrown).sum(),
        views.stream().mapToLong(TypeView::completed).sum(),
        open.size() >= MAX_JOBS || errors.size() >= MAX_JOBS);
  }

  /** The latest jobs of one type, any state, newest first. */
  public TypeDetail detail(String type, int limit) {
    List<Job> jobs = camunda.newJobSearchRequest()
        .filter(f -> f.type(type))
        .sort(s -> s.jobKey().desc())
        .page(p -> p.limit(limit))
        .send().join().items();
    Map<Long, String> orderIds = orderIds(jobs, Job::getProcessInstanceKey);
    return new TypeDetail(type, declared.get(type), jobs.stream()
        .map(j -> new JobView(j.getJobKey(), String.valueOf(j.getState()), String.valueOf(j.getKind()), j.getWorker(),
            j.getRetries(), blankToNull(j.getErrorCode()), blankToNull(j.getErrorMessage()), instant(j.getEndTime()),
            instant(j.getDeadline()), j.getProcessDefinitionId(), j.getElementId(), j.getProcessInstanceKey(),
            orderIds.get(j.getProcessInstanceKey())))
        .toList());
  }

  /** OK, RETRYING (failed, will try again), INCIDENTS (out of retries), WAITING (nothing done yet) or IDLE (never ran). */
  static String health(int outOfRetries, int retrying, int waiting, long total) {
    if (outOfRetries > 0) {
      return "INCIDENTS";
    }
    if (retrying > 0) {
      return "RETRYING";
    }
    if (total == 0) {
      return "IDLE";
    }
    return waiting > 0 && total == waiting ? "WAITING" : "OK";
  }

  private static int severity(TypeView t) {
    return switch (t.health()) {
      case "INCIDENTS" -> 0;
      case "RETRYING" -> 1;
      case "WAITING" -> 2;
      case "OK" -> 3;
      default -> 4;
    };
  }

  /** Job types in the BPMN files, with the processes that use them. */
  static Map<String, Declared> declaredTypes(Resource[] files) throws IOException {
    Map<String, String> kinds = new HashMap<>();
    Map<String, Set<String>> processes = new HashMap<>();
    for (Resource file : files) {
      String xml;
      try (InputStream in = file.getInputStream()) {
        xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
      TreeMap<Integer, String> processAt = new TreeMap<>();
      Matcher p = PROCESS.matcher(xml);
      while (p.find()) {
        processAt.put(p.start(), p.group(1));
      }
      Matcher t = TYPE.matcher(xml);
      while (t.find()) {
        String type = t.group(2);
        String kind = switch (t.group(1)) {
          case "taskListener" -> "TASK_LISTENER";
          case "executionListener" -> "EXECUTION_LISTENER";
          default -> "TASK";
        };
        kinds.merge(type, kind, (a, b) -> a.equals(b) ? a : "TASK");
        var process = processAt.floorEntry(t.start());
        processes.computeIfAbsent(type, k -> new TreeSet<>()).add(process == null ? "?" : process.getValue());
      }
    }
    Map<String, Declared> result = new TreeMap<>();
    kinds.forEach((type, kind) -> result.put(type, new Declared(kind, processes.get(type))));
    return result;
  }

  private static String kindOf(List<Job> open, List<Job> errors, Job latest) {
    Job any = !open.isEmpty() ? open.get(0) : !errors.isEmpty() ? errors.get(0) : latest;
    if (any == null || any.getKind() == null) {
      return "TASK";
    }
    return switch (any.getKind()) {
      case TASK_LISTENER -> "TASK_LISTENER";
      case EXECUTION_LISTENER -> "EXECUTION_LISTENER";
      default -> "TASK";
    };
  }

  /** The order of each job's instance, or of the instance that called it. */
  private <T> Map<Long, String> orderIds(List<T> jobs, Function<T, Long> key) {
    Map<Long, String> ids = new HashMap<>();
    jobs.stream().map(key).filter(java.util.Objects::nonNull).distinct().forEach(k -> {
      var id = orders.findOrderIdByProcessInstanceKey(k);
      if (id.isEmpty()) {
        long parent = parent(k);
        id = parent == 0 ? java.util.Optional.empty() : orders.findOrderIdByProcessInstanceKey(parent);
      }
      id.ifPresent(v -> ids.put(k, v));
    });
    return ids;
  }

  private long parent(long processInstanceKey) {
    Long known = parents.get(processInstanceKey);
    if (known != null) {
      return known;
    }
    try {
      Long parent = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join().getParentProcessInstanceKey();
      long value = parent == null ? 0 : parent;
      parents.put(processInstanceKey, value);
      return value;
    } catch (io.camunda.client.api.command.ClientException e) {
      return 0; // not searchable yet: try again next time
    }
  }

  private static int retries(Job j) {
    return j.getRetries() == null ? 0 : j.getRetries();
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}
