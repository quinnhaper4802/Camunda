package com.example.orders.process;

import com.example.orders.model.OrderItem;
import com.example.orders.promotions.PromotionService;
import com.example.orders.promotions.PromotionService.Promotion;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Evaluates the order-promotions DMN table directly (without a process instance), so the order
 * form can show the price before the order is placed. The process uses the same table in its
 * "Find automatic promotions" business rule task, so preview and real price always agree.
 */
@Component
public class PromotionDecision {

  public static final String DECISION_ID = "order-promotions";

  private final CamundaClient camunda;
  private final ObjectMapper json;

  public PromotionDecision(CamundaClient camunda, ObjectMapper json) {
    this.camunda = camunda;
    this.json = json;
  }

  public List<Promotion> automaticPromotions(String customerTier, double amount, List<OrderItem> items) {
    String output = camunda.newEvaluateDecisionCommand()
        .decisionId(DECISION_ID)
        .variables(Map.of(
            "customerTier", customerTier == null ? "STANDARD" : customerTier,
            "amount", amount,
            "items", items))
        .send()
        .join()
        .getDecisionOutput();
    try {
      List<Map<String, Object>> result = json.readValue(output, new TypeReference<>() {});
      return PromotionService.fromDecision(result);
    } catch (Exception e) {
      throw new IllegalStateException("Unexpected result of " + DECISION_ID + ": " + output, e);
    }
  }
}
