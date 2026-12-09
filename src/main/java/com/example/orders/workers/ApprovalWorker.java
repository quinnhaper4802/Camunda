package com.example.orders.workers;

import com.example.orders.config.AppProperties;
import com.example.orders.order.OrderService;
import com.example.orders.process.OrderProcessService;
import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Approval deadlines around the user task "Approve order".
 *
 * <ul>
 *   <li>Execution listener (start) on the task (approval-opened): records on the order when the
 *       decision is due and which group may make it. A listener runs as a job, like a service
 *       task, but it isn't a box in the diagram.</li>
 *   <li>"Remind approvers" (remind-approvers), behind a non-interrupting timer cycle: counts the
 *       reminder. A real system would e-mail the group; here it is logged.</li>
 *   <li>"Hand over to managers" (escalate-approval), behind a non-interrupting timer: changes the
 *       open task's candidate group to "managers" and raises its priority. The task stays open
 *       and keeps its form and data; only who sees it in Tasklist changes.</li>
 * </ul>
 */
@Component
public class ApprovalWorker {

  private static final Logger LOG = LoggerFactory.getLogger(ApprovalWorker.class);

  /** Candidate group in the BPMN (zeebe:assignmentDefinition). */
  public static final String APPROVERS = "approvers";
  public static final String MANAGERS = "managers";

  /** Priority of a handed-over task (Camunda's default is 50, the range 0 to 100). */
  public static final int ESCALATED_PRIORITY = 90;

  private final OrderService orders;
  private final OrderProcessService orderProcess;
  private final CamundaClient camunda;
  private final AppProperties properties;

  public ApprovalWorker(OrderService orders, OrderProcessService orderProcess, CamundaClient camunda,
      AppProperties properties) {
    this.orders = orders;
    this.orderProcess = orderProcess;
    this.camunda = camunda;
    this.properties = properties;
  }

  /**
   * Runs as each approval round opens. Returns the due date as "approvalDueAt", which the task's
   * due date reads; a second round gets the first round's date (the deadline is for the decision).
   */
  @JobWorker(type = "approval-opened")
  public Map<String, Object> approvalOpened(@Variable String orderId,
      @Variable(name = "approvalEscalateAfter", optional = true) String escalateAfter,
      @Variable(name = "approvalRounds", optional = true) List<Integer> rounds,
      @Variable(name = "approvalRound", optional = true) Integer round) {
    Duration after = escalateAfter == null ? properties.approval().escalateAfter() : Duration.parse(escalateAfter);
    int needed = rounds == null || rounds.isEmpty() ? 1 : rounds.size();
    Instant due = orders.recordApprovalOpened(orderId, Instant.now().plus(after), APPROVERS, needed);
    LOG.info("[approval-opened] order={} round {} of {}, due {}", orderId, round == null ? 1 : round, needed, due);
    return Map.of("approvalDueAt", due.toString());
  }

  /**
   * Task listener (event "completing") on "Approve order": the four-eyes rule. Runs whenever
   * someone completes the task, in Tasklist or through this app, before the completion counts.
   * It can let it through or deny it; a denied task simply stays open.
   *
   * <p>The decider is the task's assignee (Tasklist assigns the task to whoever works on it; the
   * dashboard assigns it to the name the approver gives). Orders needing one round accept anyone.
   */
  @JobWorker(type = "approval-four-eyes", autoComplete = false)
  public void fourEyes(ActivatedJob job, @Variable String orderId,
      @Variable(name = "approvalRound", optional = true) Integer round,
      @Variable(name = "approvalRounds", optional = true) List<Integer> rounds) {
    String assignee = job.getUserTask() == null ? null : job.getUserTask().getAssignee();
    String decider = assignee == null || assignee.isBlank() ? null : assignee.trim();
    int thisRound = round == null ? 1 : round;
    boolean fourEyes = rounds != null && rounds.size() > 1;

    String denied = null;
    if (fourEyes && decider == null) {
      denied = "Four-eyes approval: give your name (or assign the task to yourself in Tasklist) before deciding";
    } else {
      denied = orders.claimApprovalRound(orderId, thisRound, decider == null ? "unknown" : decider);
      if (!fourEyes) {
        denied = null; // one round: anyone may decide
      }
    }

    String reason = denied;
    camunda.newCompleteCommand(job)
        .withResult(r -> reason == null ? r.forUserTask() : r.forUserTask().deny(true, reason))
        .send()
        .join();
    LOG.info("[approval-four-eyes] order={} round {} by {}: {}", orderId, thisRound, decider,
        reason == null ? "accepted" : "DENIED (" + reason + ")");
  }

  @JobWorker(type = "remind-approvers")
  public void remindApprovers(@Variable String orderId) {
    String group = orders.recordApprovalReminder(orderId);
    LOG.info("[remind-approvers] order={} still waits for a decision: reminded group '{}'",
        orderId, group == null ? APPROVERS : group);
  }

  /**
   * The task may have been decided a moment before this job ran; then there is nothing to hand
   * over and the job just completes.
   */
  @JobWorker(type = "escalate-approval")
  public Map<String, Object> escalateApproval(ActivatedJob job, @Variable String orderId) {
    var taskKey = orderProcess.findOpenUserTask(job.getProcessInstanceKey(), OrderProcessService.APPROVAL_TASK);
    if (taskKey.isEmpty()) {
      LOG.info("[escalate-approval] order={} was decided in the meantime: nothing to hand over", orderId);
      return Map.of("approvalEscalated", false);
    }
    camunda.newUpdateUserTaskCommand(taskKey.get())
        .candidateGroups(MANAGERS)
        .priority(ESCALATED_PRIORITY)
        .send()
        .join();
    orders.recordApprovalEscalated(orderId, MANAGERS);
    LOG.info("[escalate-approval] order={} handed over to group '{}' (task {})", orderId, MANAGERS, taskKey.get());
    return Map.of("approvalEscalated", true);
  }
}
