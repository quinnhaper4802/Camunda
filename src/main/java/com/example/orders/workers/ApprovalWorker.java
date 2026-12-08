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

  @JobWorker(type = "approval-opened")
  public void approvalOpened(@Variable String orderId,
      @Variable(name = "approvalEscalateAfter", optional = true) String escalateAfter) {
    Duration after = escalateAfter == null ? properties.approval().escalateAfter() : Duration.parse(escalateAfter);
    Instant due = Instant.now().plus(after);
    orders.recordApprovalOpened(orderId, due, APPROVERS);
    LOG.info("[approval-opened] order={} waits for group '{}', due {}", orderId, APPROVERS, due);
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
