package com.example.orders.process;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.UserTask;
import java.math.BigDecimal;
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
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * How approvals go: what was decided, by whom, how long it took and whether it was in time. The tasks come
 * from Camunda's user task search, each decision from the variable "approved" the task left behind, the
 * amount and the hand-over to the managers from the order.
 */
@Service
public class ApprovalReport {

  /** Tasks read per report, the latest first. */
  static final int SAMPLE = 2000;
  private static final int CHUNK = 500;

  /**
   * One approval round. {@code approved}: null when the variable can't be read; {@code approver}: null when
   * nobody gave a name; {@code handedOver}: it went to the managers first.
   */
  public record Decision(String orderId, long processInstanceKey, int round, String approver, Boolean approved, Instant openedAt,
      Instant decidedAt, Instant dueAt, long tookMs, boolean late, boolean handedOver, BigDecimal amount) {}

  /** {@code approver}: null = decided without a name. */
  public record Approver(String approver, int decided, int approved, int rejected, int late, Long medianMs, BigDecimal approvedAmount) {}

  /**
   * {@code fourEyes}: orders with two rounds; {@code withdrawn}: tasks that ended without a decision, such as
   * cancelled orders; {@code open} and {@code overdue}: waiting right now; {@code more}: older ones left out.
   */
  public record Report(Instant from, Instant to, int decided, int approved, int rejected, int late, int handedOver, int fourEyes,
      long withdrawn, long open, long overdue, Long medianMs, Long p90Ms, List<Approver> approvers, List<Decision> slowest,
      List<Decision> latest, boolean more) {}

  private final CamundaClient camunda;
  private final OrderRepository orders;

  public ApprovalReport(CamundaClient camunda, OrderRepository orders) {
    this.camunda = camunda;
    this.orders = orders;
  }

  public Report report(int days) {
    Instant now = Instant.now();
    Instant from = now.minus(Duration.ofDays(days));
    OffsetDateTime since = from.atOffset(ZoneOffset.UTC);
    var found = camunda.newUserTaskSearchRequest()
        .filter(f -> f.elementId(OrderProcessService.APPROVAL_TASK).state(UserTaskState.COMPLETED).completionDate(d -> d.gte(since)))
        .sort(s -> s.completionDate().desc()).page(p -> p.limit(SAMPLE)).send().join();
    List<UserTask> tasks = found.items();
    List<Long> keys = tasks.stream().map(UserTask::getProcessInstanceKey).distinct().toList();
    Map<Long, Boolean> outcome = new HashMap<>();
    Map<Long, OrderEntity> byInstance = new HashMap<>();
    for (int i = 0; i < keys.size(); i += CHUNK) {
      List<Long> chunk = keys.subList(i, Math.min(keys.size(), i + CHUNK));
      camunda.newVariableSearchRequest().filter(f -> f.processInstanceKey(k -> k.in(chunk)).name("approved"))
          .page(p -> p.limit(chunk.size() * 4)).send().join().items().stream()
          .filter(v -> v.getScopeKey().equals(v.getProcessInstanceKey()))
          .forEach(v -> outcome.put(v.getProcessInstanceKey(), "true".equals(v.getValue())));
      orders.findByProcessInstanceKeyIn(chunk).forEach(o -> byInstance.put(o.getProcessInstanceKey(), o));
    }
    long withdrawn = total(f -> f.elementId(OrderProcessService.APPROVAL_TASK).state(UserTaskState.CANCELED).completionDate(d -> d.gte(since)));
    long open = total(f -> f.elementId(OrderProcessService.APPROVAL_TASK).state(UserTaskState.CREATED));
    long overdue = total(f -> f.elementId(OrderProcessService.APPROVAL_TASK).state(UserTaskState.CREATED)
        .dueDate(d -> d.lt(now.atOffset(ZoneOffset.UTC))));
    Long all = found.page() == null ? null : found.page().totalItems();
    return summary(from, now, decisions(tasks, outcome, byInstance), withdrawn, open, overdue, all != null && all > tasks.size());
  }

  private long total(java.util.function.Consumer<io.camunda.client.api.search.filter.UserTaskFilter> filter) {
    var r = camunda.newUserTaskSearchRequest().filter(filter).page(p -> p.limit(1)).send().join();
    return r.page() == null || r.page().totalItems() == null ? r.items().size() : r.page().totalItems();
  }

  /**
   * One decision per completed task, the latest first. An instance keeps one value of "approved", that of its last
   * round; there only was a next round because the one before it said yes.
   */
  static List<Decision> decisions(List<UserTask> tasks, Map<Long, Boolean> outcome, Map<Long, OrderEntity> orders) {
    Map<Long, List<UserTask>> byInstance = tasks.stream().filter(t -> t.getCreationDate() != null && t.getCompletionDate() != null)
        .collect(Collectors.groupingBy(UserTask::getProcessInstanceKey, LinkedHashMap::new, Collectors.toCollection(ArrayList::new)));
    List<Decision> decisions = new ArrayList<>();
    byInstance.forEach((key, rounds) -> {
      rounds.sort(Comparator.comparing(UserTask::getCompletionDate));
      OrderEntity order = orders.get(key);
      for (int i = 0; i < rounds.size(); i++) {
        UserTask t = rounds.get(i);
        Instant opened = t.getCreationDate().toInstant();
        Instant decided = t.getCompletionDate().toInstant();
        Instant due = t.getDueDate() == null ? null : t.getDueDate().toInstant();
        String approver = t.getAssignee() == null || t.getAssignee().isBlank() ? null : t.getAssignee().trim();
        decisions.add(new Decision(order == null ? null : order.getOrderId(), key, i + 1, approver,
            i + 1 < rounds.size() ? Boolean.TRUE : outcome.get(key), opened, decided, due,
            Math.max(0, Duration.between(opened, decided).toMillis()), due != null && decided.isAfter(due),
            order != null && order.getApprovalEscalatedAt() != null && !decided.isBefore(order.getApprovalEscalatedAt()),
            order == null ? null : order.getAmount()));
      }
    });
    decisions.sort(Comparator.comparing(Decision::decidedAt).reversed());
    return decisions;
  }

  static Report summary(Instant from, Instant to, List<Decision> decisions, long withdrawn, long open, long overdue, boolean more) {
    // Names that differ only in case are one person
    Map<String, List<Decision>> byApprover = decisions.stream()
        .collect(Collectors.groupingBy(d -> d.approver() == null ? "" : d.approver().toLowerCase(java.util.Locale.ROOT)));
    List<Approver> approvers = byApprover.values().stream().map(ds -> new Approver(ds.get(0).approver(), ds.size(), count(ds, true),
            count(ds, false), (int) ds.stream().filter(Decision::late).count(), median(ds, 50),
            ds.stream().filter(d -> Boolean.TRUE.equals(d.approved()) && d.amount() != null).map(Decision::amount).reduce(BigDecimal.ZERO, BigDecimal::add)))
        .sorted(Comparator.comparingInt(Approver::decided).reversed().thenComparing(Approver::approver, Comparator.nullsLast(Comparator.naturalOrder())))
        .toList();
    return new Report(from, to, decisions.size(), count(decisions, true), count(decisions, false),
        (int) decisions.stream().filter(Decision::late).count(), (int) decisions.stream().filter(Decision::handedOver).count(),
        (int) decisions.stream().filter(d -> d.round() == 2).count(), withdrawn, open, overdue, median(decisions, 50), median(decisions, 90), approvers,
        decisions.stream().sorted(Comparator.comparingLong(Decision::tookMs).reversed()).limit(5).toList(),
        decisions.stream().limit(10).toList(), more);
  }

  private static int count(List<Decision> decisions, boolean approved) {
    return (int) decisions.stream().filter(d -> d.approved() != null && d.approved() == approved).count();
  }

  private static Long median(List<Decision> decisions, int percent) {
    List<Long> sorted = decisions.stream().map(Decision::tookMs).sorted().toList();
    return sorted.isEmpty() ? null : CycleTimes.percentile(sorted, percent);
  }
}
