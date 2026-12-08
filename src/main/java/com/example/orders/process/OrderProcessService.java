package com.example.orders.process;

import com.example.orders.config.AppProperties;
import com.example.orders.model.OrderRequest;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.IncidentState;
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

  /** Element types that are containers, not steps a person would call "where the order is". */
  private static final Set<ElementInstanceType> NOT_A_STEP = Set.of(
      ElementInstanceType.PROCESS,
      ElementInstanceType.MULTI_INSTANCE_BODY,
      ElementInstanceType.EVENT_SUB_PROCESS);

  private final CamundaClient camunda;
  private final AppProperties properties;

  public OrderProcessService(CamundaClient camunda, AppProperties properties) {
    this.camunda = camunda;
    this.properties = properties;
  }

  /** Starts an instance of order-process and returns its key. */
  public long start(String orderId, OrderRequest request) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("orderId", orderId);
    variables.put("orderSource", "api");
    variables.put("customerEmail", request.customerEmail());
    variables.put("customerTier", request.customerTier() == null ? "STANDARD" : request.customerTier());
    variables.put("amount", request.amount());
    variables.put("items", request.items());
    variables.put("paymentMethod", request.paymentMethod() == null ? "VISA" : request.paymentMethod());
    variables.put("simulateShippingOutage", request.simulateShippingOutage());
    variables.put("aiModel", properties.ai().model());

    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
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

  /** Current state, active steps and open incidents of the order and its child processes. */
  public ProcessStatus status(Long processInstanceKey) {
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
          steps, incidents, null);
    } catch (ClientException e) {
      // e.g. 404 right after start: the search data hasn't caught up with the engine yet
      return ProcessStatus.unavailable("Camunda could not return the status yet: " + e.getMessage());
    }
  }
}
