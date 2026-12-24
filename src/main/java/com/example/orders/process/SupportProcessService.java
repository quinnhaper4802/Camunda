package com.example.orders.process;

import com.example.orders.config.AppProperties;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import com.example.orders.support.SupportConflictException;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * What this app asks of Camunda for support cases: start support-case, activate the steps an
 * agent picks inside its ad-hoc sub-process, and complete the "Call the customer" user task.
 */
@Service
public class SupportProcessService {

  public static final String PROCESS_ID = "support-case";
  public static final String AD_HOC = "AdHoc_HandleCase";
  public static final String CALL_TASK = "Task_CallCustomer";

  /** The activity of the ad-hoc sub-process for each kind of step. */
  static final Map<String, String> ACTIVITY = Map.of(
      SupportCaseService.REFUND, "Task_Refund",
      SupportCaseService.REPLACEMENT, "Task_SendReplacement",
      SupportCaseService.GIFT_CARD, "Task_GiftCard",
      SupportCaseService.CALLBACK, CALL_TASK,
      SupportCaseService.CLOSE, "Task_CloseCase");

  private static final int SEARCH_ATTEMPTS = 7;
  private static final long SEARCH_RETRY_DELAY_MS = 500;

  /** The process of a case Claude handles: an AI Agent sub-process picks the steps. */
  public static final String AI_PROCESS_ID = "support-case-ai";

  private final CamundaClient camunda;
  private final OrderProcessService orderProcess;
  private final AppProperties properties;

  public SupportProcessService(CamundaClient camunda, OrderProcessService orderProcess, AppProperties properties) {
    this.camunda = camunda;
    this.orderProcess = orderProcess;
    this.properties = properties;
  }

  /**
   * Starts the case's process and returns its key: support-case-ai if Claude handles the case,
   * support-case if a person does.
   */
  public long start(SupportCaseEntity supportCase, List<String> initialSteps) {
    return supportCase.isHandledByClaude() ? startForClaude(supportCase) : startForPerson(supportCase, initialSteps);
  }

  /** Starts support-case, where a person picks the steps. */
  public long startForPerson(SupportCaseEntity supportCase, List<String> initialSteps) {
    return startForPerson(supportCase, initialSteps, false);
  }

  /**
   * Starts support-case for a case Claude couldn't handle. The customer heard "we're on it"
   * already, so this instance doesn't say it again (handedOver).
   */
  public long startAfterHandOver(SupportCaseEntity supportCase) {
    return startForPerson(supportCase, List.of(), true);
  }

  private long startForPerson(SupportCaseEntity supportCase, List<String> initialSteps, boolean handedOver) {
    Map<String, Object> variables = commonVariables(supportCase);
    variables.put("handedOver", handedOver);
    // Read by the ad-hoc sub-process's activeElementsCollection: the steps it starts with by itself
    variables.put("initialSteps", initialSteps.stream().map(ACTIVITY::get).toList());
    variables.put("caseClosed", false); // the completion condition
    return create(PROCESS_ID, variables);
  }

  private long startForClaude(SupportCaseEntity supportCase) {
    Map<String, Object> variables = commonVariables(supportCase);
    variables.put("description", supportCase.getDescription()); // goes into Claude's prompt
    variables.put("aiModel", properties.ai().model());
    return create(AI_PROCESS_ID, variables);
  }

  private static Map<String, Object> commonVariables(SupportCaseEntity supportCase) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("caseId", supportCase.getCaseId());
    variables.put("orderId", supportCase.getOrderId());
    variables.put("customerEmail", supportCase.getCustomerEmail());
    variables.put("topic", supportCase.getTopic());
    return variables;
  }

  private long create(String processId, Map<String, Object> variables) {
    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /**
   * Activates the activity for this kind of step in the case's ad-hoc sub-process. The variables
   * (the action id, an amount) become local variables of that one activation, so two refunds
   * running at the same time each see their own.
   *
   * @throws SupportConflictException if the case's ad-hoc sub-process isn't active (any more)
   */
  public void activate(Long processInstanceKey, String kind, Map<String, Object> variables) {
    if (processInstanceKey == null) {
      throw new SupportConflictException("The case has no process instance yet.");
    }
    long adHocKey = findAdHoc(processInstanceKey).orElseThrow(() -> new SupportConflictException(
        "The case is not open in Camunda (or Camunda's search data hasn't caught up yet)."));
    try {
      camunda.newActivateAdHocSubProcessActivitiesCommand(String.valueOf(adHocKey))
          .activateElement(ACTIVITY.get(kind), variables)
          .send().join();
    } catch (ClientException e) {
      if (e.getMessage() != null && e.getMessage().contains("NOT_FOUND")) {
        throw new SupportConflictException("The case was closed in Camunda just now.");
      }
      throw e;
    }
  }

  /**
   * Completes the open "Call the customer" user task, as an agent would in Tasklist.
   *
   * @throws SupportConflictException if no such task is open
   */
  public void completeCall(Long processInstanceKey, String note) {
    if (processInstanceKey == null
        || !orderProcess.completeOpenUserTask(processInstanceKey, CALL_TASK, Map.of("callNote", note))) {
      throw new SupportConflictException(
          "No call is waiting in Camunda (or Camunda's search data hasn't caught up yet).");
    }
  }

  public ProcessStatus status(Long processInstanceKey) {
    return orderProcess.status(processInstanceKey, false);
  }

  /** The element instance key of the case's active ad-hoc sub-process (retried: search data lags). */
  private java.util.Optional<Long> findAdHoc(long processInstanceKey) {
    for (int attempt = 1; ; attempt++) {
      var found = camunda.newElementInstanceSearchRequest()
          .filter(f -> f.processInstanceKey(processInstanceKey).elementId(AD_HOC).state(ElementInstanceState.ACTIVE))
          .send().join().items().stream()
          .findFirst();
      if (found.isPresent()) {
        return java.util.Optional.of(found.get().getElementInstanceKey());
      }
      if (attempt == SEARCH_ATTEMPTS) {
        return java.util.Optional.empty();
      }
      try {
        Thread.sleep(SEARCH_RETRY_DELAY_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return java.util.Optional.empty();
      }
    }
  }
}
