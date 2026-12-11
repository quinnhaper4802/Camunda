package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.UserTask;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * How long people take with the app's user tasks: per kind of task (approve order, inspect returned item, call
 * the customer) and per person, from the user task search. "Time to finish" runs from the moment Camunda
 * created the task to its completion, so it includes the time nobody had picked it up yet.
 */
@Service
public class TaskTimes {

  /** At most this many completed and this many open tasks are read; {@code sampled} says when there were more. */
  static final int SAMPLE = 2000;

  /** A user task, reduced to what the report needs. {@code completed}: null while it's open. */
  record Row(String elementId, String name, String processId, String assignee, Instant created, Instant completed,
      Instant due) {}

  /** Times in seconds; null when there's nothing to measure. */
  public record Kind(String elementId, String name, String processId, int completed, Long typicalSeconds,
      Long slowSeconds, int lateCompleted, int open, int unassigned, int overdue, Long oldestOpenSeconds) {}

  public record Person(String assignee, int completed, Long typicalSeconds, int open, int overdue) {}

  public record Report(int days, Instant since, int completed, int open, boolean sampled, List<Kind> kinds,
      List<Person> people) {}

  private final CamundaClient camunda;

  public TaskTimes(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public Report report(int days) {
    Instant now = Instant.now();
    OffsetDateTime since = OffsetDateTime.now().minusDays(days);
    List<UserTask> done = camunda.newUserTaskSearchRequest()
        .filter(f -> f.state(UserTaskState.COMPLETED).completionDate(d -> d.gte(since)))
        .sort(s -> s.completionDate().desc()).page(p -> p.limit(SAMPLE)).send().join().items();
    List<UserTask> open = camunda.newUserTaskSearchRequest()
        .filter(f -> f.state(UserTaskState.CREATED))
        .sort(s -> s.creationDate().asc()).page(p -> p.limit(SAMPLE)).send().join().items();
    return summarize(days, since.toInstant(), rows(done), rows(open), now, done.size() >= SAMPLE || open.size() >= SAMPLE);
  }

  private static List<Row> rows(List<UserTask> tasks) {
    return tasks.stream().filter(t -> TaskInbox.PROCESSES.contains(t.getBpmnProcessId()) && t.getCreationDate() != null)
        .map(t -> new Row(t.getElementId(), t.getName(), t.getBpmnProcessId(), t.getAssignee(), t.getCreationDate().toInstant(),
            t.getCompletionDate() == null ? null : t.getCompletionDate().toInstant(),
            t.getDueDate() == null ? null : t.getDueDate().toInstant()))
        .toList();
  }

  static Report summarize(int days, Instant since, List<Row> done, List<Row> open, Instant now, boolean sampled) {
    Map<String, List<Row>> doneByKind = done.stream().collect(Collectors.groupingBy(Row::elementId));
    Map<String, List<Row>> openByKind = open.stream().collect(Collectors.groupingBy(Row::elementId));
    Map<String, Row> anyOfKind = new LinkedHashMap<>();
    done.forEach(r -> anyOfKind.putIfAbsent(r.elementId(), r));
    open.forEach(r -> anyOfKind.putIfAbsent(r.elementId(), r));

    List<Kind> kinds = anyOfKind.values().stream().map(k -> {
      List<Row> d = doneByKind.getOrDefault(k.elementId(), List.of());
      List<Row> o = openByKind.getOrDefault(k.elementId(), List.of());
      List<Long> took = sorted(d.stream().map(r -> Duration.between(r.created(), r.completed()).toSeconds()).toList());
      return new Kind(k.elementId(), k.name() == null ? k.elementId() : k.name(), k.processId(), d.size(),
          percentile(took, 50), percentile(took, 90),
          (int) d.stream().filter(r -> r.due() != null && r.completed().isAfter(r.due())).count(),
          o.size(), (int) o.stream().filter(r -> r.assignee() == null).count(), (int) o.stream().filter(r -> overdue(r, now)).count(),
          o.stream().map(Row::created).min(Comparator.naturalOrder()).map(c -> Duration.between(c, now).toSeconds()).orElse(null));
    }).sorted(Comparator.comparingInt((Kind k) -> k.open() + k.completed()).reversed().thenComparing(Kind::elementId)).toList();

    Map<String, List<Row>> doneBy = done.stream().filter(r -> r.assignee() != null).collect(Collectors.groupingBy(Row::assignee));
    Map<String, List<Row>> openBy = open.stream().filter(r -> r.assignee() != null).collect(Collectors.groupingBy(Row::assignee));
    List<String> names = new ArrayList<>(doneBy.keySet());
    openBy.keySet().stream().filter(n -> !doneBy.containsKey(n)).forEach(names::add);
    List<Person> people = names.stream().map(n -> {
      List<Row> d = doneBy.getOrDefault(n, List.of());
      List<Row> o = openBy.getOrDefault(n, List.of());
      return new Person(n, d.size(), percentile(sorted(d.stream().map(r -> Duration.between(r.created(), r.completed()).toSeconds()).toList()), 50),
          o.size(), (int) o.stream().filter(r -> overdue(r, now)).count());
    }).sorted(Comparator.comparingInt((Person p) -> p.completed() + p.open()).reversed().thenComparing(Person::assignee)).toList();
    return new Report(days, since, done.size(), open.size(), sampled, kinds, people);
  }

  private static boolean overdue(Row r, Instant now) {
    return r.due() != null && r.due().isBefore(now);
  }

  private static List<Long> sorted(List<Long> values) {
    return values.stream().sorted().toList();
  }

  /** Nearest rank: the smallest value with at least p% of the values at or below it. */
  static Long percentile(List<Long> sorted, int p) {
    if (sorted.isEmpty()) return null;
    int rank = (int) Math.ceil(p / 100.0 * sorted.size());
    return sorted.get(Math.max(0, rank - 1));
  }
}
