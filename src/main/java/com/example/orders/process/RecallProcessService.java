package com.example.orders.process;

import com.example.orders.recall.RecallEntity;
import io.camunda.client.CamundaClient;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Starts recall-process for a recall. The process broadcasts the "ProductRecalled" signal. */
@Service
public class RecallProcessService {

  public static final String PROCESS_ID = "recall-process";
  /** Signal name; order-process.bpmn catches it in the "Product recalled?" event subprocess. */
  public static final String SIGNAL = "ProductRecalled";

  private final CamundaClient camunda;

  public RecallProcessService(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public long start(RecallEntity recall) {
    return camunda.newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(Map.of(
            "recallId", recall.getRecallId(),
            "sku", recall.getSku(),
            "productName", recall.getProductName(),
            "reason", recall.getReason()))
        .send()
        .join()
        .getProcessInstanceKey();
  }
}
