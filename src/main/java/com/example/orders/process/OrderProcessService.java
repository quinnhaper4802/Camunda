package com.example.orders.process;

import com.example.orders.config.AppProperties;
import com.example.orders.model.OrderRequest;
import com.example.orders.order.OrderConflictException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Everything this app asks of Camunda: start orders, send messages, read live status. */
@Service
public class OrderProcessService {

  public static final String PROCESS_ID = "order-process";
  public static final String DELIVERY_MESSAGE = "DeliveryConfirmed";
  public static final String CANCEL_MESSAGE = "CancelOrder";
  public static final String ADDRESS_MESSAGE = "AddressChangeRequested";
  public static final String APPROVAL_TASK = "UserTask_ApproveOrder";

  /** Element types that are containers, not steps a person would call "where the order is". */
  private static final Set<ElementInstanceType> NOT_A_STEP = Set.of(
      ElementInstanceType.PROCESS,
      ElementInstanceType.MULTI_INSTANCE_BODY,
      ElementInstanceType.EVENT_SUB_PROCESS,
      // The wrapper Camunda puts around each activity an ad-hoc sub-process runs
      ElementInstanceType.AD_HOC_SUB_PROCESS_INNER_INSTANCE);

  private final CamundaClient camunda;
  private final AppProperties properties;
  private final ObjectMapper json;

  public OrderProcessService(CamundaClient camunda, AppProperties properties, ObjectMapper json) {
    this.camunda = camunda;
    this.properties = properties;
    this.json = json;
  }

  /** Starts an instance of order-process and returns its key. */
  public long start(String orderId, String source, OrderRequest request) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("orderId", orderId);
    variables.put("orderSource", source);
    variables.put("customerEmail", request.customerEmail());
    variables.put("customerTier", request.customerTier() == null ? "STANDARD" : request.customerTier());
    variables.put("amount", request.amount());
    variables.put("items", request.items());
    variables.put("paymentMethod", request.paymentMethod() == null ? "VISA" : request.paymentMethod());
    variables.put("simulateShippingOutage", request.simulateShippingOutage());
    variables.put("aiModel", properties.ai().model());
    variables.put("promoCode", request.promoCode() == null || request.promoCode().isBlank()
        ? null : request.promoCode().trim().toUpperCase(java.util.Locale.ROOT));
    variables.put("shippingAddress", request.shippingAddress() == null || request.shippingAddress().isBlank()
        ? null : request.shippingAddress().strip());
    variables.put("giftCardCode", com.example.orders.giftcards.GiftCardService.normalize(request.giftCardCode()));
    variables.put("shippingCountry", shippingCountry(request));
    variables.put("expressShipping", Boolean.TRUE.equals(request.expressShipping()));

    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /** The destination country in capitals; Germany, where the warehouse is, if none was given. */
  public static String shippingCountry(OrderRequest request) {
    return request.shippingCountry() == null || request.shippingCountry().isBlank()
        ? "DE" : request.shippingCountry().trim().toUpperCase(java.util.Locale.ROOT);
  }

  /** Delivery confirmed by the warehouse. Buffered for 5 minutes if nobody is waiting yet. */
  public long confirmDelivery(String orderId) {
    return camunda.newPublishMessageCommand()
        .messageName(DELIVERY_MESSAGE)
        .correlationKey(orderId)
        .timeToLive(Duration.ofMinutes(5))
        .variables(Map.of("deliveredAt", Instant.now().toString()))
        .send()
        .join()
        .getMessageKey();
  }

  /** Customer cancels. Not buffered: a cancel only counts while the order is running. */
  /**
   * Asks the running order to change its delivery address: the message starts the non-interrupting
   * event subprocess "Customer changes address", which may run any number of times.
   */
  public long requestAddressChange(String orderId, String address) {
    return camunda.newPublishMessageCommand()
        .messageName(ADDRESS_MESSAGE)
        .correlationKey(orderId)
        .timeToLive(Duration.ZERO) // the order is running (checked by the caller): it is listening
        .variables(Map.of("requestedAddress", address.strip(),
            "addressChangeRequestedAt", Instant.now().toString()))
        .send()
        .join()
        .getMessageKey();
  }

  public long cancel(String orderId) {
    return camunda.newPublishMessageCommand()
        .messageName(CANCEL_MESSAGE)
        .correlationKey(orderId)
        .timeToLive(Duration.ZERO)
        .variables(Map.of("cancelledAt", Instant.now().toString()))
        .send()
        .join()
        .getMessageKey();
  }

  /**
   * Completes the open "Approve order" user task, the same as an approver would in Tasklist.
   *
   * @throws OrderConflictException if the order isn't waiting for approval
   */
  public void decideApproval(Long processInstanceKey, boolean approved, String comment, String approver) {
    if (processInstanceKey == null) {
      throw new OrderConflictException("The order has no process instance yet.");
    }
    Map<String, Object> variables = new HashMap<>();
    variables.put("approved", approved);
    variables.put("approvalComment", comment == null ? "" : comment);
    // The search API lags behind the engine: right after round 1 of a four-eyes approval it can
    // still return round 1's task, which no longer exists. Then skip that key and search again.
    java.util.Set<Long> gone = new java.util.HashSet<>();
    for (int attempt = 1; attempt <= GONE_TASK_ATTEMPTS; attempt++) {
      var found = findOpenUserTask(processInstanceKey, APPROVAL_TASK, gone);
      if (found.isEmpty()) {
        throw new OrderConflictException(gone.isEmpty()
            ? "The order is not waiting for approval (or Camunda's search data hasn't caught up yet)."
            : "The approval moved on just now (the next round is opening). Try again in a moment.");
      }
      long taskKey = found.get();
      try {
        if (approver != null && !approver.isBlank()) {
          // Like claiming it in Tasklist: the task listener checks the assignee (four-eyes rule)
          camunda.newAssignUserTaskCommand(taskKey).assignee(approver.trim()).allowOverride(true).send().join();
        }
        camunda.newCompleteUserTaskCommand(taskKey).variables(variables).send().join();
        return;
      } catch (ClientException e) {
        String denial = deniedReason(e.getMessage());
        if (denial != null) {
          throw new OrderConflictException(denial);
        }
        if (!taskGone(e.getMessage())) {
          throw e;
        }
        LOG.info("[approval] user task {} of instance {} no longer exists (search data behind); searching again",
            taskKey, processInstanceKey);
        gone.add(taskKey);
      }
    }
    throw new OrderConflictException("The approval moved on just now (the next round is opening). Try again in a moment.");
  }

  /** True if Camunda rejected a user task command because the task no longer exists. */
  static boolean taskGone(String message) {
    return message != null && message.contains("NOT_FOUND") && message.toLowerCase(java.util.Locale.ROOT).contains("user task");
  }

  /** The reason a task listener gave for denying a completion, if that's what the error is. */
  static String deniedReason(String message) {
    if (message == null || !message.toLowerCase(java.util.Locale.ROOT).contains("denied")) {
      return null;
    }
    var m = java.util.regex.Pattern.compile("[Rr]eason to deny: '([^']*)'").matcher(message);
    return m.find() ? m.group(1) : "The approval was denied by a task listener.";
  }

  /**
   * Completes the open user task with this element id in the process instance, as a person
   * would in Tasklist. Returns false if no such task is open.
   *
   * <p>The task is found through Camunda's search API, which lags a little behind the engine: a
   * task that was just created may not be searchable yet. So an empty result is retried for up
   * to about 3 seconds before giving up.
   */
  public boolean completeOpenUserTask(long processInstanceKey, String elementId, Map<String, Object> variables) {
    var taskKey = findOpenUserTask(processInstanceKey, elementId);
    taskKey.ifPresent(key -> camunda.newCompleteUserTaskCommand(key).variables(variables).send().join());
    return taskKey.isPresent();
  }

  /**
   * The key of the open user task with this element id in the process instance, if there is one.
   * Retried for up to about 3 seconds, because the search data lags a little behind the engine.
   */
  public java.util.Optional<Long> findOpenUserTask(long processInstanceKey, String elementId) {
    return findOpenUserTask(processInstanceKey, elementId, java.util.Set.of());
  }

  /** Like {@link #findOpenUserTask(long, String)}, but skips tasks known to be gone already. */
  java.util.Optional<Long> findOpenUserTask(long processInstanceKey, String elementId, java.util.Set<Long> skip) {
    for (int attempt = 1; ; attempt++) {
      var task = camunda.newUserTaskSearchRequest()
          .filter(f -> f.processInstanceKey(processInstanceKey)
              .elementId(elementId)
              .state(UserTaskState.CREATED))
          .send().join().items().stream()
          .filter(t -> !skip.contains(t.getUserTaskKey()))
          .findFirst();
      if (task.isPresent()) {
        return java.util.Optional.of(task.get().getUserTaskKey());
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

  private static final int SEARCH_ATTEMPTS = 7;
  private static final long SEARCH_RETRY_DELAY_MS = 500;
  /** How often decideApproval looks for the task again when the one it found was already gone. */
  private static final int GONE_TASK_ATTEMPTS = 3;
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OrderProcessService.class);

  /** Current state, active steps and open incidents of the order and its child processes. */
  public ProcessStatus status(Long processInstanceKey) {
    return status(processInstanceKey, true);
  }

  /** Same, for any process instance; withAiReview also reads the order's "aiReview" variable. */
  public ProcessStatus status(Long processInstanceKey, boolean withAiReview) {
    if (processInstanceKey == null) {
      return ProcessStatus.unavailable("The process instance has not been registered yet.");
    }
    try {
      ProcessInstance root = camunda.newProcessInstanceGetRequest(processInstanceKey).send().join();

      List<ProcessInstance> instances = new ArrayList<>();
      instances.add(root);
      instances.addAll(camunda.newProcessInstanceSearchRequest()
          .filter(f -> f.parentProcessInstanceKey(processInstanceKey))
          .send().join().items());

      List<ProcessStatus.Step> steps = new ArrayList<>();
      List<ProcessStatus.IncidentInfo> incidents = new ArrayList<>();
      for (ProcessInstance instance : instances) {
        long key = instance.getProcessInstanceKey();
        String process = instance.getProcessDefinitionId();

        camunda.newElementInstanceSearchRequest()
            .filter(f -> f.processInstanceKey(key).state(ElementInstanceState.ACTIVE))
            .page(p -> p.limit(100))
            .send().join().items().stream()
            .filter(e -> !NOT_A_STEP.contains(e.getType()))
            .forEach(e -> steps.add(new ProcessStatus.Step(
                process, e.getElementId(), e.getElementName(), String.valueOf(e.getType()))));

        camunda.newIncidentSearchRequest()
            .filter(f -> f.processInstanceKey(key).state(IncidentState.ACTIVE))
            .send().join().items()
            .forEach(i -> incidents.add(new ProcessStatus.IncidentInfo(
                process, i.getElementId(), String.valueOf(i.getErrorType()), i.getErrorMessage())));
      }

      return new ProcessStatus(true, String.valueOf(root.getState()),
          Boolean.TRUE.equals(root.getHasIncident()) || !incidents.isEmpty(),
          steps, incidents, withAiReview ? aiReview(processInstanceKey) : null, null);
    } catch (ClientException e) {
      // e.g. 404 right after start: the search data hasn't caught up with the engine yet
      return ProcessStatus.unavailable("Camunda could not return the status yet: " + e.getMessage());
    }
  }

  /** The "aiReview" variable written by the AI risk review step, or null if it didn't run. */
  private Map<String, Object> aiReview(long processInstanceKey) {
    return camunda.newVariableSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).name("aiReview"))
        .send().join().items().stream()
        .findFirst()
        .map(variable -> {
          try {
            return json.readValue(variable.getValue(), new TypeReference<Map<String, Object>>() {});
          } catch (Exception e) {
            return Map.<String, Object>of("reason", "Could not read the AI review: " + e.getMessage());
          }
        })
        .orElse(null);
  }
}
