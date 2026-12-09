package com.example.orders.stockreport;

import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Starts the stock report now (instead of waiting for the timer) by publishing the message
 * "StockReportRequested". The message start event needs no correlation key, so every publish
 * starts a new instance.
 */
@Component
public class StockReportTrigger {

  public static final String REQUESTED_MESSAGE = "StockReportRequested";

  private final CamundaClient camunda;

  public StockReportTrigger(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public long requestReport(String requestedBy) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("reportTrigger", StockReportService.REQUESTED);
    variables.put("requestedBy", requestedBy);
    return camunda.newPublishMessageCommand()
        .messageName(REQUESTED_MESSAGE)
        .withoutCorrelationKey()
        .timeToLive(Duration.ZERO) // a start event is always listening: no need to keep the message
        .variables(variables)
        .send()
        .join()
        .getMessageKey();
  }
}
