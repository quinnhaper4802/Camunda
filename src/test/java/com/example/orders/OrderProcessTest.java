package com.example.orders;

import static io.camunda.process.test.api.CamundaAssert.assertThat;
import org.assertj.core.api.Assertions;

import com.example.orders.model.OrderItem;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.CamundaSpringProcessTest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.testcontainers.DockerClientFactory;

/**
 * End-to-end tests of order-process (and its shipping-process child) against a real Camunda
 * engine that Camunda Process Test starts in Docker (Testcontainers).
 *
 * <p>Skipped automatically when Docker isn't running. The app's own @JobWorker beans do the
 * service tasks and write to an in-memory database. Connector tasks (REST, AI agent) are mocked
 * because no connectors runtime runs in the test; the tests play the approver (user task), the
 * warehouse and the customer (messages) and the clock (timer).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:process-test;DB_CLOSE_DELAY=-1")
@CamundaSpringProcessTest
@EnabledIf("dockerAvailable")
class OrderProcessTest {

  private static final String REST_CONNECTOR = "io.camunda:http-json:1";
  private static final String AI_AGENT = "io.camunda.agenticai:aiagent:1";

  @Autowired private CamundaClient client;
  @Autowired private CamundaProcessTestContext processTestContext;
  @Autowired private OrderService orders;
  @Autowired private OrderProcessService orderProcess;

  static boolean dockerAvailable() {
    try {
      return DockerClientFactory.instance().isDockerAvailable();
    } catch (Throwable e) {
      return false;
    }
  }

  @BeforeEach
  void mockConnectors() {
    processTestContext.mockJobWorker(REST_CONNECTOR)
        .thenComplete(Map.of("amountUsd", 270.5, "exchangeRateDate", "2026-12-07"));
    processTestContext.mockJobWorker(AI_AGENT).thenComplete(Map.of("aiReview",
        Map.of("recommendation", "REVIEW", "riskScore", 60, "reason", "Large first order")));
  }

  @Test
  void smallOrderWithSeveralItemsIsShippedAndCompleted() {
    ProcessInstanceEvent instance = startOrder("ORD-1", 250.0, "STANDARD", "VISA", "SKU-1", "SKU-2");

    assertThat(instance)
        .hasActiveElements("CallActivity_ShipAndDeliver")
        .hasCompletedElements("Task_ReserveStock", "Task_CheckReservations", "Task_ChargeCard",
            "Task_GetUsdAmount")
        .hasNotActivatedElements("UserTask_ApproveOrder", "Task_AiRiskReview")
        .hasVariable("amountUsd", 270.5);

    confirmDelivery("ORD-1");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyCompleted", "End_Completed")
        .hasVariableNames("transactionId", "trackingNumber", "deliveredAt");
    Assertions.assertThat(orders.get("ORD-1").getStatus()).isEqualTo(OrderStatus.COMPLETED);
  }

  @Test
  void outOfStockItemCancelsTheOrder() {
    ProcessInstanceEvent instance = startOrder("ORD-2", 100.0, "STANDARD", "VISA", "SKU-1", "OOS-42");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyOutOfStock", "End_OutOfStock")
        .hasNotActivatedElements("Task_ChargeCard")
        .hasVariable("stockCheck", Map.of("inStock", false, "missingSkus", List.of("OOS-42")));
    Assertions.assertThat(orders.get("ORD-2").getStatus()).isEqualTo(OrderStatus.CANCELLED_NO_STOCK);
  }

  @Test
  void largeOrderGetsAiReviewAndIsRejectedByTheApprover() {
    ProcessInstanceEvent instance = startOrder("ORD-3", 5000.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance)
        .hasCompletedElements("Task_AiRiskReview")
        .hasActiveElements("UserTask_ApproveOrder")
        .hasVariable("aiReview",
            Map.of("recommendation", "REVIEW", "riskScore", 60, "reason", "Large first order"));

    processTestContext.completeUserTask("UserTask_ApproveOrder",
        Map.of("approved", false, "approvalComment", "Too risky"));

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyRejected", "End_Rejected")
        .hasNotActivatedElements("Task_ChargeCard");
  }

  @Test
  void unavailableAiFallsBackToManualReview() {
    processTestContext.mockJobWorker(AI_AGENT).thenThrowBpmnError("AI_UNAVAILABLE");

    ProcessInstanceEvent instance = startOrder("ORD-4", 5000.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance)
        .hasCompletedElements("Boundary_AiUnavailable", "Task_MarkAiUnavailable")
        .hasActiveElements("UserTask_ApproveOrder");

    processTestContext.completeUserTask("UserTask_ApproveOrder", Map.of("approved", true));

    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
  }

  @Test
  void approvalFromTheDashboardCompletesTheUserTask() {
    ProcessInstanceEvent instance = startOrder("ORD-11", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    // Same call as POST /orders/{id}/approval; retried because the search data lags a moment
    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        orderProcess.decideApproval(instance.getProcessInstanceKey(), true, "Known customer"));

    assertThat(instance)
        .hasCompletedElements("UserTask_ApproveOrder", "Task_ChargeCard")
        .hasVariable("approvalComment", "Known customer")
        .hasActiveElements("CallActivity_ShipAndDeliver");
  }

  @Test
  void vipOrderSkipsApproval() {
    ProcessInstanceEvent instance = startOrder("ORD-5", 5000.0, "VIP", "VISA", "SKU-1");

    assertThat(instance)
        .hasActiveElements("CallActivity_ShipAndDeliver")
        .hasNotActivatedElements("UserTask_ApproveOrder", "Task_AiRiskReview")
        .hasVariable("needsApproval", false);
  }

  @Test
  void declinedCardEndsInPaymentFailed() {
    ProcessInstanceEvent instance = startOrder("ORD-6", 80.0, "STANDARD", "DECLINED-CARD", "SKU-1");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Boundary_CardDeclined", "Task_NotifyPaymentFailed", "End_PaymentFailed")
        .hasNotActivatedElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-6").getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
  }

  @Test
  void exchangeRateOutageDoesNotStopTheOrder() {
    processTestContext.mockJobWorker(REST_CONNECTOR).thenThrowBpmnError("RATE_UNAVAILABLE");

    ProcessInstanceEvent instance = startOrder("ORD-7", 120.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance)
        .hasCompletedElements("Boundary_RateUnavailable")
        .hasActiveElements("CallActivity_ShipAndDeliver");
  }

  @Test
  void cancelAfterPaymentRefundsTheCard() {
    ProcessInstanceEvent instance = startOrder("ORD-8", 90.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");

    cancel("ORD-8");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("StartEvent_CancelRequested", "Task_RefundPayment",
            "Task_NotifyCancelled", "End_CancelledByCustomer")
        .hasTerminatedElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-8").getRefundId()).isNotNull();
    Assertions.assertThat(orders.get("ORD-8").getStatus()).isEqualTo(OrderStatus.CANCELLED);
  }

  @Test
  void cancelBeforePaymentNeedsNoRefund() {
    ProcessInstanceEvent instance = startOrder("ORD-9", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    cancel("ORD-9");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyCancelled", "End_CancelledByCustomer")
        .hasNotActivatedElements("Task_ChargeCard", "Task_RefundPayment");
  }

  @Test
  void lateDeliveryIsEscalatedButTheOrderKeepsWaiting() {
    ProcessInstanceEvent instance = startOrder("ORD-10", 60.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");

    // Move the engine clock past the 10-minute delivery timer in shipping-process
    processTestContext.increaseTime(Duration.ofMinutes(11));

    assertThat(instance)
        .hasCompletedElements("Boundary_DeliveryLate", "Task_NotifyDelayed", "End_DelayCommunicated")
        .hasActiveElements("CallActivity_ShipAndDeliver");

    confirmDelivery("ORD-10");

    assertThat(instance).isCompleted().hasCompletedElements("End_Completed");
  }

  private ProcessInstanceEvent startOrder(
      String orderId, double amount, String tier, String paymentMethod, String... skus) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("orderId", orderId);
    variables.put("orderSource", "test");
    variables.put("customerEmail", "customer@example.com");
    variables.put("customerTier", tier);
    variables.put("amount", amount);
    variables.put("items", Arrays.stream(skus).map(sku -> new OrderItem(sku, 1)).toList());
    variables.put("paymentMethod", paymentMethod);
    variables.put("simulateShippingOutage", false);

    return client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(variables)
        .send()
        .join();
  }

  private void confirmDelivery(String orderId) {
    publish("DeliveryConfirmed", orderId, Map.of("deliveredAt", "2026-12-07T10:00:00Z"));
  }

  private void cancel(String orderId) {
    publish("CancelOrder", orderId, Map.of("cancelledAt", "2026-12-07T10:00:00Z"));
  }

  private void publish(String message, String orderId, Map<String, Object> variables) {
    client.newPublishMessageCommand()
        .messageName(message)
        .correlationKey(orderId)
        .variables(variables)
        .send()
        .join();
  }
}
