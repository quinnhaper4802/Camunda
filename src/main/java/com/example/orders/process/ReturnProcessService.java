package com.example.orders.process;

import com.example.orders.config.AppProperties;
import com.example.orders.order.OrderEntity;
import com.example.orders.returns.ReturnConflictException;
import com.example.orders.returns.ReturnEntity;
import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** What this app asks of Camunda for returns: start return-process, send messages, finish the inspection. */
@Service
public class ReturnProcessService {

  public static final String PROCESS_ID = "return-process";
  public static final String ITEM_RECEIVED_MESSAGE = "ReturnItemReceived";
  public static final String INSPECTION_TASK = "UserTask_InspectReturn";

  private final CamundaClient camunda;
  private final AppProperties properties;
  private final OrderProcessService orderProcess;

  public ReturnProcessService(CamundaClient camunda, AppProperties properties, OrderProcessService orderProcess) {
    this.camunda = camunda;
    this.properties = properties;
    this.orderProcess = orderProcess;
  }

  /** Starts an instance of return-process and returns its key. */
  public long start(ReturnEntity ret, OrderEntity order) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("returnId", ret.getReturnId());
    variables.put("orderId", ret.getOrderId());
    variables.put("customerEmail", order.getCustomerEmail());
    variables.put("amount", order.getAmountToPay());
    variables.put("reason", ret.getReason());
    variables.put("customerComment", ret.getCustomerComment() == null ? "" : ret.getCustomerComment());
    // ISO-8601 duration (e.g. PT336H), read by the "Item not sent back in time" timer
    variables.put("returnShippingDeadline", properties.returns().shippingDeadline().toString());
    // Document references of the customer's photos (POST /returns/{id}/photos fills it in)
    variables.put("damagePhotos", java.util.List.of());

    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /** The parcel arrived at the warehouse. Buffered for 10 minutes in case the process isn't waiting yet. */
  public long itemReceived(String returnId) {
    return camunda.newPublishMessageCommand()
        .messageName(ITEM_RECEIVED_MESSAGE)
        .correlationKey(returnId)
        .timeToLive(Duration.ofMinutes(10))
        .variables(Map.of("itemReceivedAt", Instant.now().toString()))
        .send()
        .join()
        .getMessageKey();
  }

  /**
   * Completes the open "Inspect returned item" user task, the same as a warehouse user in Tasklist.
   *
   * @throws ReturnConflictException if the return isn't waiting for inspection
   */
  public void inspect(Long processInstanceKey, boolean accepted, String condition, String note) {
    if (processInstanceKey == null) {
      throw new ReturnConflictException("The return has no process instance yet.");
    }
    Map<String, Object> variables = new HashMap<>();
    variables.put("accepted", accepted);
    variables.put("condition", condition);
    variables.put("inspectionNote", note == null ? "" : note);
    if (!orderProcess.completeOpenUserTask(processInstanceKey, INSPECTION_TASK, variables)) {
      throw new ReturnConflictException(
          "The return is not waiting for inspection (or Camunda's search data hasn't caught up yet).");
    }
  }

  public ProcessStatus status(Long processInstanceKey) {
    return orderProcess.status(processInstanceKey, false);
  }
}
