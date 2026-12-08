package com.example.orders;

import static io.camunda.process.test.api.CamundaAssert.assertThat;

import com.example.orders.model.OrderItem;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.CamundaSpringProcessTest;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * End-to-end tests of order-process against a real Camunda engine.
 *
 * <p>@CamundaSpringProcessTest starts Camunda in Docker (Testcontainers), so Docker Desktop must
 * be running. The real @JobWorker beans of this app handle the service tasks; the tests only
 * play the human (user task), the warehouse (message) and the clock (timer).
 */
@SpringBootTest
@CamundaSpringProcessTest
class OrderProcessTest {

  @Autowired private CamundaClient client;
  @Autowired private CamundaProcessTestContext processTestContext;

  @Test
  void smallOrderIsShippedAndCompletedWhenDeliveryIsConfirmed() {
    ProcessInstanceEvent instance = startOrder("ORD-1", 250.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance).hasActiveElements("ReceiveTask_AwaitDelivery");

    client.newPublishMessageCommand()
        .messageName("DeliveryConfirmed")
        .correlationKey("ORD-1")
        .variables(Map.of("deliveredAt", "2026-12-07T10:00:00Z"))
        .send()
        .join();

    assertThat(instance)
        .isCompleted()
        .hasCompletedElementsInOrder(
            "Task_CheckStock", "Task_DecideApproval", "Task_ChargeCard",
            "Task_ShipOrder", "ReceiveTask_AwaitDelivery", "Task_NotifyCompleted", "End_Completed")
        .hasNotActivatedElements("UserTask_ApproveOrder")
        .hasVariableNames("transactionId", "trackingNumber", "deliveredAt");
  }

  @Test
  void outOfStockOrderIsCancelled() {
    ProcessInstanceEvent instance = startOrder("ORD-2", 100.0, "STANDARD", "VISA", "OOS-42");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyOutOfStock", "End_OutOfStock")
        .hasVariable("inStock", false);
  }

  @Test
  void largeOrderNeedsApprovalAndIsRejected() {
    ProcessInstanceEvent instance = startOrder("ORD-3", 5000.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    processTestContext.completeUserTask(
        "UserTask_ApproveOrder",
        Map.of("approved", false, "approvalComment", "Too risky"));

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyRejected", "End_Rejected")
        .hasNotActivatedElements("Task_ChargeCard");
  }

  @Test
  void largeOrderFromVipCustomerSkipsApproval() {
    ProcessInstanceEvent instance = startOrder("ORD-4", 5000.0, "VIP", "VISA", "SKU-1");

    assertThat(instance)
        .hasActiveElements("ReceiveTask_AwaitDelivery")
        .hasNotActivatedElements("UserTask_ApproveOrder")
        .hasVariable("needsApproval", false);
  }

  @Test
  void declinedCardEndsInPaymentFailed() {
    ProcessInstanceEvent instance = startOrder("ORD-5", 80.0, "STANDARD", "DECLINED-CARD", "SKU-1");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Boundary_CardDeclined", "Task_NotifyPaymentFailed", "End_PaymentFailed")
        .hasNotActivatedElements("Task_ShipOrder");
  }

  @Test
  void missingDeliveryConfirmationEscalatesAfterTimeout() {
    ProcessInstanceEvent instance = startOrder("ORD-6", 60.0, "STANDARD", "VISA", "SKU-1");

    assertThat(instance).hasActiveElements("ReceiveTask_AwaitDelivery");

    // Move the engine clock past the 10-minute timer instead of really waiting
    processTestContext.increaseTime(Duration.ofMinutes(11));

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Boundary_DeliveryTimeout", "Task_NotifyLate", "End_DeliveryDelayed");
  }

  private ProcessInstanceEvent startOrder(
      String orderId, double amount, String tier, String paymentMethod, String sku) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("orderId", orderId);
    variables.put("customerEmail", "customer@example.com");
    variables.put("customerTier", tier);
    variables.put("amount", amount);
    variables.put("items", List.of(new OrderItem(sku, 1)));
    variables.put("paymentMethod", paymentMethod);
    variables.put("simulateShippingOutage", false);

    return client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(variables)
        .send()
        .join();
  }
}
