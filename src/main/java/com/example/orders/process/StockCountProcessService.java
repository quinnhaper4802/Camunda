package com.example.orders.process;

import com.example.orders.stockcount.StockCounts;
import com.example.orders.stockcount.StockCounts.Count;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Starts stock-count and completes its user tasks: one "Count the shelf" per product (parallel multi-instance),
 * then "Approve the corrections" when a difference is big.
 */
@Service
public class StockCountProcessService {

  public static final String PROCESS_ID = "stock-count";
  static final String COUNT_TASK = "UserTask_CountShelf";
  static final String APPROVE_TASK = "UserTask_ApproveCorrections";

  private final CamundaClient camunda;
  private final StockCounts counts;
  private final String countWithin;

  public StockCountProcessService(CamundaClient camunda, StockCounts counts,
      @Value("${app.stock-count.count-within:PT8H}") String countWithin) {
    this.camunda = camunda;
    this.counts = counts;
    this.countWithin = countWithin;
  }

  public Count start(List<String> skus, String by) {
    Count c = counts.create(skus, by);
    try {
      long key = camunda.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion()
          .variables(Map.of("countId", c.countId(), "skus", c.lines().stream().map(StockCounts.Line::sku).toList(),
              "countWithin", countWithin))
          .send().join().getProcessInstanceKey();
      counts.started(c.countId(), key);
      return counts.get(c.countId());
    } catch (RuntimeException e) {
      counts.notStarted(c.countId());
      throw e;
    }
  }

  /** Writes the shelf down and completes its task with what was counted and what the books said. */
  public Count count(String countId, String sku, int counted, String by) {
    Count c = counts.get(countId);
    long taskKey = countTask(c.processInstanceKey(), sku).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
        "The task for " + sku + " isn't open (counted already, or Camunda's search data hasn't caught up: try again in a moment)"));
    StockCounts.Line line = counts.count(countId, sku, counted, by);
    try {
      if (by != null) {
        camunda.newAssignUserTaskCommand(taskKey).assignee(by).allowOverride(true).send().join();
      }
      camunda.newCompleteUserTaskCommand(taskKey).variables(Map.of("counted", counted, "books", line.books())).send().join();
    } catch (RuntimeException e) {
      counts.uncount(countId, sku);
      throw e;
    }
    return counts.get(countId);
  }

  public Count decide(String countId, boolean approved, String by) {
    counts.deciding(countId, by);
    Count c = counts.get(countId);
    long taskKey = openTasks(c.processInstanceKey(), APPROVE_TASK).stream().findFirst().map(UserTask::getUserTaskKey)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "The approval task isn't open yet: try again in a moment"));
    if (by != null) {
      camunda.newAssignUserTaskCommand(taskKey).assignee(by).allowOverride(true).send().join();
    }
    camunda.newCompleteUserTaskCommand(taskKey).variables(Map.of("approved", approved)).send().join();
    return counts.get(countId);
  }

  /** The open "Count the shelf" task whose sku (its multi-instance input element) is this one. */
  Optional<Long> countTask(Long processInstanceKey, String sku) {
    List<UserTask> open = openTasks(processInstanceKey, COUNT_TASK);
    if (open.isEmpty()) {
      return Optional.empty();
    }
    List<Variable> skus = camunda.newVariableSearchRequest().filter(f -> f.processInstanceKey(processInstanceKey).name("sku"))
        .page(p -> p.limit(200)).send().join().items();
    String wanted = "\"" + sku.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    return open.stream().filter(t -> skus.stream().anyMatch(v -> v.getScopeKey().equals(t.getElementInstanceKey()) && wanted.equals(v.getValue())))
        .map(UserTask::getUserTaskKey).findFirst();
  }

  private List<UserTask> openTasks(Long processInstanceKey, String elementId) {
    if (processInstanceKey == null) return List.of();
    return camunda.newUserTaskSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).elementId(elementId).state(UserTaskState.CREATED))
        .page(p -> p.limit(200)).send().join().items();
  }
}
