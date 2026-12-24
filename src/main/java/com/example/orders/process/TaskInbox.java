package com.example.orders.process;

import com.example.orders.stockcount.StockCountRepository;

import com.example.orders.order.OrderRepository;
import com.example.orders.returns.ReturnRepository;
import com.example.orders.support.SupportCaseRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.UserTask;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * One inbox for the open user tasks of all the app's processes (approvals, return inspections,
 * call backs), with what Tasklist does to them before anyone completes them: claim, assign,
 * unassign, change priority and due date. Completing stays where the task's data is (the order,
 * return or support case), so each kind keeps its own checks.
 */
@Service
public class TaskInbox {

  public static final int MAX_TASKS = 200;
  static final Set<String> PROCESSES = Set.of("order-process", "return-process", "support-case", "support-case-ai", "stock-count");

  private final StockCountRepository stockCounts;
  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final ReturnRepository returns;
  private final SupportCaseRepository cases;

  /**
   * Changes this app made a moment ago. Camunda's search data lags a few seconds behind the
   * engine, so without this a task claimed just now would still look free (and could be given
   * to someone else without "take over"), and the inbox would briefly show the old values.
   */
  private final java.util.Map<Long, Recent> recent = new java.util.concurrent.ConcurrentHashMap<>();
  static final java.time.Duration REMEMBER = java.time.Duration.ofSeconds(30);

  private record Recent(String assignee, int priority, Instant due, Instant at) {}

  public TaskInbox(CamundaClient camunda, OrderRepository orders, ReturnRepository returns,
      SupportCaseRepository cases, StockCountRepository stockCounts) {
    this.camunda = camunda;
    this.stockCounts = stockCounts;
    this.orders = orders;
    this.returns = returns;
    this.cases = cases;
  }

  public enum View { ALL, UNASSIGNED, MINE, OVERDUE }

  /** What the task is about: an ORDER, a RETURN or a support CASE, by its id in this app. */
  public record Subject(String type, String id) {}

  public record TaskView(long userTaskKey, String name, String processId, String elementId, long processInstanceKey,
      String assignee, List<String> candidateGroups, int priority, Instant dueDate, Instant createdAt,
      boolean overdue, Subject subject) {}

  public record Inbox(List<TaskView> tasks, long open, long unassigned, long overdue) {}

  /** Open tasks, highest priority first, then the oldest. {@code me} is who MINE means. */
  public Inbox list(View view, String me, String group, int limit) {
    List<UserTask> found = camunda.newUserTaskSearchRequest()
        .filter(f -> {
          f.state(UserTaskState.CREATED);
          if (group != null && !group.isBlank()) {
            f.candidateGroup(group);
          }
        })
        .sort(s -> s.priority().desc())
        .page(p -> p.limit(MAX_TASKS))
        .send().join().items();
    Instant now = Instant.now();
    recent.values().removeIf(r -> r.at().isBefore(now.minus(REMEMBER)));
    List<TaskView> ours = found.stream().filter(t -> PROCESSES.contains(t.getBpmnProcessId())).map(t -> view(t, now)).toList();
    long unassigned = ours.stream().filter(t -> t.assignee() == null).count();
    long overdue = ours.stream().filter(TaskView::overdue).count();
    List<TaskView> tasks = ours.stream()
        .filter(t -> switch (view) {
          case ALL -> true;
          case UNASSIGNED -> t.assignee() == null;
          case MINE -> me != null && me.equalsIgnoreCase(t.assignee());
          case OVERDUE -> t.overdue();
        })
        .sorted(java.util.Comparator.comparingInt(TaskView::priority).reversed()
            .thenComparing(TaskView::createdAt, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
        .limit(limit)
        .toList();
    return new Inbox(tasks, ours.size(), unassigned, overdue);
  }

  public TaskView get(long userTaskKey) {
    return view(find(userTaskKey), Instant.now());
  }

  /** Claim (assign to yourself) or assign to someone else. Taking over someone's task needs {@code override}. */
  public TaskView assign(long userTaskKey, String assignee, boolean override) {
    UserTask task = find(userTaskKey);
    TaskView now = view(task, Instant.now());
    if (now.assignee() != null && !now.assignee().equalsIgnoreCase(assignee) && !override) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "The task is assigned to " + now.assignee() + ". Take it over to assign it anyway.");
    }
    run(() -> camunda.newAssignUserTaskCommand(userTaskKey).assignee(assignee).allowOverride(true).send().join());
    return remember(task, assignee, now.priority(), now.dueDate());
  }

  public TaskView unassign(long userTaskKey) {
    UserTask task = find(userTaskKey);
    TaskView now = view(task, Instant.now());
    if (now.assignee() != null || !blank(task.getAssignee())) {
      run(() -> camunda.newUnassignUserTaskCommand(userTaskKey).send().join());
    }
    return remember(task, null, now.priority(), now.dueDate());
  }

  /** New priority (0-100) and/or due date; {@code clearDueDate} removes it. */
  public TaskView update(long userTaskKey, Integer priority, Instant dueDate, boolean clearDueDate) {
    UserTask task = find(userTaskKey);
    TaskView now = view(task, Instant.now());
    run(() -> {
      var command = camunda.newUpdateUserTaskCommand(userTaskKey);
      if (priority != null) {
        command = command.priority(priority);
      }
      if (clearDueDate) {
        command = command.clearDueDate();
      } else if (dueDate != null) {
        command = command.dueDate(dueDate.toString());
      }
      command.send().join();
    });
    Instant due = clearDueDate ? null : dueDate != null ? dueDate : now.dueDate();
    return remember(task, now.assignee(), priority != null ? priority : now.priority(), due);
  }

  private TaskView remember(UserTask task, String assignee, int priority, Instant due) {
    Instant now = Instant.now();
    recent.put(task.getUserTaskKey(), new Recent(assignee, priority, due, now));
    return view(task, now, assignee, priority, due);
  }

  private UserTask find(long userTaskKey) {
    UserTask task;
    try {
      task = camunda.newUserTaskGetRequest(userTaskKey).send().join();
    } catch (ClientException e) {
      if (e instanceof ClientHttpException http && http.code() == 404) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No user task " + userTaskKey + ".");
      }
      throw e;
    }
    if (!PROCESSES.contains(task.getBpmnProcessId())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No user task " + userTaskKey + " in this app's processes.");
    }
    if (task.getState() != UserTaskState.CREATED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "The task is " + String.valueOf(task.getState()).toLowerCase(Locale.ROOT) + ", not open.");
    }
    return task;
  }

  /** Commands on a task that was completed a moment ago fail with 404 in Camunda: that's a conflict here. */
  private static void run(Runnable command) {
    try {
      command.run();
    } catch (ClientException e) {
      if (e instanceof ClientHttpException http && (http.code() == 404 || http.code() == 409)) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "The task is no longer open.");
      }
      throw e;
    }
  }

  /** The task as Camunda's search data has it, with this app's own changes of the last seconds on top. */
  private TaskView view(UserTask t, Instant now) {
    Recent r = recent.get(t.getUserTaskKey());
    if (r != null && r.at().isAfter(now.minus(REMEMBER))) {
      return view(t, now, r.assignee(), r.priority(), r.due());
    }
    return view(t, now, t.getAssignee(), priority(t), instant(t.getDueDate()));
  }

  private TaskView view(UserTask t, Instant now, String assignee, int priority, Instant due) {
    return new TaskView(t.getUserTaskKey(), t.getName(), t.getBpmnProcessId(), t.getElementId(),
        t.getProcessInstanceKey(), blank(assignee) ? null : assignee,
        t.getCandidateGroups() == null ? List.of() : t.getCandidateGroups(), priority, due,
        instant(t.getCreationDate()), due != null && due.isBefore(now), subject(t));
  }

  private Subject subject(UserTask t) {
    Long key = t.getProcessInstanceKey();
    return switch (t.getBpmnProcessId()) {
      case "order-process" -> orders.findOrderIdByProcessInstanceKey(key).map(id -> new Subject("ORDER", id)).orElse(null);
      case "return-process" -> returns.findReturnIdByProcessInstanceKey(key).map(id -> new Subject("RETURN", id)).orElse(null);
      case "support-case", "support-case-ai" -> cases.findCaseIdByProcessInstanceKey(key).map(id -> new Subject("CASE", id)).orElse(null);
      case "stock-count" -> stockCounts.findCountIdByProcessInstanceKey(key).map(id -> new Subject("STOCK_COUNT", id)).orElse(null);
      default -> null;
    };
  }

  private static int priority(UserTask t) {
    return t.getPriority() == null ? 0 : t.getPriority();
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}
