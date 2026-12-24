package com.example.orders;

import static io.camunda.process.test.api.CamundaAssert.assertThat;
import org.assertj.core.api.Assertions;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.RestockTrigger;
import com.example.orders.inventory.StockReservationEntity;
import com.example.orders.model.OrderItem;
import io.camunda.process.test.api.assertions.ProcessInstanceSelectors;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import com.example.orders.process.RecallProcessService;
import com.example.orders.process.ReturnProcessService;
import com.example.orders.promotions.PromotionService;
import com.example.orders.recall.RecallEntity;
import com.example.orders.recall.RecallService;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnService;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.process.SubscriptionProcessService;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.subscriptions.SubscriptionStatus;
import java.time.Instant;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.CamundaSpringProcessTest;
import java.math.BigDecimal;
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
 * End-to-end tests of order-process (with its shipping-process child), restock-process,
 * return-process, recall-process, subscription-process, stock-report and support-case against a real Camunda
 * engine that Camunda Process Test starts in Docker (Testcontainers).
 *
 * <p>Skipped automatically when Docker isn't running. The app's own @JobWorker beans do the
 * service tasks and write to an in-memory database. Connector tasks (REST, AI agent) are mocked
 * because no connectors runtime runs in the test; the tests play the approver (user task), the
 * warehouse and the customer (messages) and the clock (timer).
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:process-test;DB_CLOSE_DELAY=-1",
    // All test orders share one address within minutes: keep the velocity check out of the other tests
    "app.fraud.velocity-limit=1000"})
@CamundaSpringProcessTest
@EnabledIf("dockerAvailable")
class OrderProcessTest {

  private static final String REST_CONNECTOR = "io.camunda:http-json:1";
  private static final String AI_AGENT = "io.camunda.agenticai:aiagent:1";

  @Autowired private CamundaClient client;
  @Autowired private CamundaProcessTestContext processTestContext;
  @Autowired private OrderService orders;
  @Autowired private OrderProcessService orderProcess;
  @Autowired private InventoryService inventory;
  @Autowired private RestockTrigger restockTrigger;
  @Autowired private com.example.orders.stockreport.StockReportTrigger stockReportTrigger;
  @Autowired private com.example.orders.stockreport.StockReportService stockReports;
  @Autowired private ReturnService returns;
  @Autowired private ReturnProcessService returnProcess;
  @Autowired private PromotionService promotions;
  @Autowired private RecallService recalls;
  @Autowired private RecallProcessService recallProcess;
  @Autowired private SubscriptionService subscriptions;
  @Autowired private SubscriptionProcessService subscriptionProcess;
  @Autowired private com.example.orders.giftcards.GiftCardService giftCards;
  @Autowired private com.example.orders.support.SupportCaseService support;
  @Autowired private com.example.orders.process.SupportProcessService supportProcess;
  @Autowired private com.example.orders.process.OpsProcessService ops;
  @Autowired private com.example.orders.process.HeatmapService heatmaps;
  @Autowired private com.example.orders.process.ShippingDecision shippingDecision;
  @Autowired private com.example.orders.suppliers.QuoteService quotes;
  @Autowired private com.example.orders.suppliers.SupplierPortal supplierPortal;
  @Autowired private com.example.orders.suppliers.SupplierSimulator supplierSimulator;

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
        .hasNotActivatedElements("Task_PlaceBackorder") // unknown product: nothing to wait for
        .hasVariable("stockCheck", Map.of("inStock", false, "missingSkus", List.of("OOS-42"), "canWait", false));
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
        orderProcess.decideApproval(instance.getProcessInstanceKey(), true, "Known customer", null));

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

  // ---------- Operator repairs (incident retry, process instance modification) ----------

  /** Starts a small order whose "Ship order" job keeps failing, and waits for the incident. */
  private com.example.orders.process.OpsProcessService.Situation stuckInShipping(String orderId) {
    Map<String, Object> variables = orderVariables(orderId, 50.0, "STANDARD", "VISA", null,
        List.of(new OrderItem("SKU-1", 1)));
    variables.put("simulateShippingOutage", true);
    ProcessInstanceEvent instance = client.newCreateInstanceCommand().bpmnProcessId("order-process")
        .latestVersion().variables(variables).send().join();
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
    return org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(60)).ignoreExceptions()
        .until(() -> ops.situation(instance.getProcessInstanceKey()), s -> s.incidentKey() != null);
  }

  @Test
  void aFailedShipmentIsRetriedAfterTheOutage() {
    var stuck = stuckInShipping("ORD-OPS1");

    ops.retryShipping(stuck);

    assertThat(ProcessInstanceSelectors.byKey(stuck.shippingInstanceKey()))
        .hasCompletedElements("Task_ShipOrder")
        .hasActiveElements("ReceiveTask_AwaitDelivery");
    Assertions.assertThat(orders.get("ORD-OPS1").getTrackingNumber()).startsWith("TRK-");
  }

  @Test
  void aBrokenStepIsSkippedByModification() {
    var stuck = stuckInShipping("ORD-OPS2");

    ops.skipShipping(stuck, "MANUAL-123456");

    assertThat(ProcessInstanceSelectors.byKey(stuck.shippingInstanceKey()))
        .hasTerminatedElements("Task_ShipOrder")
        .hasActiveElements("ReceiveTask_AwaitDelivery")
        .hasVariable("trackingNumber", "MANUAL-123456")
        .hasNoActiveIncidents();
    confirmDelivery("ORD-OPS2"); // the rest of the process runs as usual
    assertThat(ProcessInstanceSelectors.byKey(stuck.shippingInstanceKey())).isCompleted();
  }

  @Test
  void theAiReviewIsReRunByModification() {
    ProcessInstanceEvent instance = startOrder("ORD-OPS3", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");
    var waiting = org.awaitility.Awaitility.await().ignoreExceptions()
        .until(() -> ops.situation(instance.getProcessInstanceKey()), s -> s.approvalElementKey() != null);

    ops.rerunAiReview(waiting);

    assertThat(instance)
        .hasTerminatedElements("UserTask_ApproveOrder")
        .hasActiveElements("UserTask_ApproveOrder"); // the review ran again and opened the approval again
  }

  // ---------- Shipping carrier (business rule task calling a decision requirements graph) ----------

  @Test
  void theCarrierIsChosenByTheDecisionGraph() {
    Map<String, Object> variables = orderVariables("ORD-SC1", 50.0, "STANDARD", "VISA", null,
        List.of(new OrderItem("SKU-1", 1)));
    variables.put("shippingCountry", "NL");
    variables.put("expressShipping", false);
    ProcessInstanceEvent instance = client.newCreateInstanceCommand().bpmnProcessId("order-process")
        .latestVersion().variables(variables).send().join();
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");

    // "Choose carrier" ran in the shipping child before "Ship order", which records the choice
    org.awaitility.Awaitility.await().untilAsserted(() -> {
      var order = orders.get("ORD-SC1");
      Assertions.assertThat(order.getCarrier()).isEqualTo("DHL");
      Assertions.assertThat(order.getCarrierService()).isEqualTo("Europaket");
      Assertions.assertThat(order.getShippingCost()).isEqualByComparingTo("12.90");
    });
    var explanation = org.awaitility.Awaitility.await().ignoreExceptions()
        .until(() -> shippingDecision.forOrder(instance.getProcessInstanceKey()), java.util.Optional::isPresent).get();
    Assertions.assertThat(explanation.decisions()).extracting(d -> d.decisionId())
        .containsExactlyInAnyOrder("parcelSize", "shippingZone", "shipping-carrier");
  }

  @Test
  void aQuoteEvaluatesTheRequiredDecisionsFirst() {
    var quote = shippingDecision.quote("DE", true, List.of(new OrderItem("SKU-1", 7)));
    Assertions.assertThat(quote.choice().carrier()).isEqualTo("DHL");
    Assertions.assertThat(quote.choice().service()).isEqualTo("Express");
    Assertions.assertThat(quote.decisions()).extracting(d -> d.decisionId())
        .containsExactly("parcelSize", "shippingZone", "shipping-carrier");
    Assertions.assertThat(quote.decisions().get(0).ruleId()).isEqualTo("Rule_Large");
    Assertions.assertThat(shippingDecision.quote("US", false, List.of(new OrderItem("SKU-1", 1))).choice().cost())
        .isEqualByComparingTo("39.90");
  }

  @Test
  void theHeatmapCountsWhereOrdersWait() {
    ProcessInstanceEvent instance = startOrder("ORD-HM1", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    // Statistics come from the search data, which lags a moment behind the engine
    var heat = org.awaitility.Awaitility.await().ignoreExceptions()
        .until(() -> heatmaps.heatmap("order-process", com.example.orders.process.HeatmapService.Window.RUNNING),
            h -> h.steps().stream().anyMatch(s -> s.elementId().equals("UserTask_ApproveOrder") && s.here() >= 1));
    var approval = heat.steps().stream().filter(s -> s.elementId().equals("UserTask_ApproveOrder")).findFirst().get();
    Assertions.assertThat(approval.name()).isEqualTo("Approve order");
    Assertions.assertThat(approval.oldestSince()).isNotNull();
    Assertions.assertThat(heat.instances()).isGreaterThanOrEqualTo(1);
    Assertions.assertThat(heatmaps.waiting("order-process", "UserTask_ApproveOrder", 50))
        .anyMatch(w -> w.processInstanceKey() == instance.getProcessInstanceKey());
    Assertions.assertThat(heatmaps.diagram("order-process")).contains("BPMNShape");
  }

  // ---------- Delivery address (non-interrupting message event subprocess) ----------

  @Test
  void addressChangesWhileTheOrderWaitsAndTheParcelGoesThere() {
    Map<String, Object> variables = orderVariables("ORD-AD1", 5000.0, "STANDARD", "VISA", null,
        List.of(new OrderItem("SKU-1", 1)));
    variables.put("shippingAddress", "Old Street 1, Berlin");
    ProcessInstanceEvent instance = client.newCreateInstanceCommand().bpmnProcessId("order-process")
        .latestVersion().variables(variables).send().join();
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    orderProcess.requestAddressChange("ORD-AD1", "New Road 5, Hamburg");
    assertThat(instance)
        .hasCompletedElements("Task_ChangeAddress", "Task_NotifyAddressChanged", "End_AddressChanged")
        .hasActiveElements("UserTask_ApproveOrder") // non-interrupting: the order just carries on
        .hasVariable("shippingAddress", "New Road 5, Hamburg");

    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        orderProcess.decideApproval(instance.getProcessInstanceKey(), true, null, "anna"));
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-AD1").getShippedTo()).isEqualTo("New Road 5, Hamburg");
  }

  @Test
  void addressChangeAfterHandOverIsRefusedByTheProcess() {
    ProcessInstanceEvent instance = startOrder("ORD-AD2", 50.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");

    orderProcess.requestAddressChange("ORD-AD2", "Too Late 1"); // the API would say 409; the process checks too
    assertThat(instance).hasCompletedElements("Task_NotifyAddressRefused", "End_AddressRefused");
    Assertions.assertThat(orders.get("ORD-AD2").getAddressChangeNote()).startsWith("Refused");
  }

  // ---------- Stock report (timer start event, second start event by message) ----------

  @Test
  void stockReportRunsOnRequestAndTellsPurchasing() {
    inventory.save("T-EMPTY", "Empty shelf", 0, 3, 10);
    stockReportTrigger.requestReport("tester");

    org.awaitility.Awaitility.await().untilAsserted(() -> Assertions.assertThat(stockReports.latest())
        .anySatisfy(r -> {
          Assertions.assertThat(r.trigger()).isEqualTo("request");
          Assertions.assertThat(r.requestedBy()).isEqualTo("tester");
          Assertions.assertThat(r.lines()).extracting(l -> l.sku()).contains("T-EMPTY");
          Assertions.assertThat(r.notifiedAt()).isNotNull(); // "Send report to purchasing" ran
        }));
  }

  @Test
  void stockReportStartsByItselfEveryFiveMinutes() {
    processTestContext.increaseTime(Duration.ofMinutes(6)); // the timer start event fires

    org.awaitility.Awaitility.await().untilAsserted(() -> Assertions.assertThat(stockReports.latest())
        .anySatisfy(r -> Assertions.assertThat(r.trigger()).isEqualTo("schedule")));
  }

  // ---------- Support case (ad-hoc sub-process) ----------

  @Test
  void supportStepsRunWhenPickedAndClosingCancelsWhatIsLeft() {
    startOrder("ORD-SC1", 50.0, "STANDARD", "VISA", "SKU-1");
    org.awaitility.Awaitility.await().untilAsserted(() ->
        Assertions.assertThat(orders.get("ORD-SC1").getTransactionId()).isNotNull()); // paid
    long caseInstance = openCase("ORD-SC1", "LATE_DELIVERY");
    // activeElementsCollection: a late delivery starts with a call back, nothing else
    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .hasActiveElements("AdHoc_HandleCase", "Task_CallCustomer")
        .hasNotActivatedElements("Task_Refund", "Task_CloseCase");

    String caseId = support.latest(1).get(0).getCaseId();
    String refund = startStep(caseId, com.example.orders.support.SupportCaseService.REFUND, new java.math.BigDecimal("10"), null);
    org.awaitility.Awaitility.await().untilAsserted(() -> Assertions.assertThat(support.actions(caseId))
        .filteredOn(a -> a.getActionId().equals(refund)).singleElement()
        .satisfies(a -> Assertions.assertThat(a.getStatus()).isEqualTo("DONE")));
    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .hasCompletedElements("Task_Refund")
        .hasActiveElements("AdHoc_HandleCase", "Task_CallCustomer"); // the case stays open

    startStep(caseId, com.example.orders.support.SupportCaseService.CLOSE, null, "Refunded the shipping");
    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .isCompleted()
        .hasCompletedElements("Task_CloseCase", "AdHoc_HandleCase", "Task_NotifyClosed", "End_CaseClosed")
        .hasTerminatedElements("Task_CallCustomer"); // cancelRemainingInstances
    Assertions.assertThat(support.get(caseId).getStatus()).isEqualTo("CLOSED");
    Assertions.assertThat(support.get(caseId).getLastNotification()).isEqualTo("CASE_CLOSED");
  }

  @Test
  void theCallCompletesTheUserTaskAndTheCaseStaysOpen() {
    startOrder("ORD-SC2", 50.0, "STANDARD", "VISA", "SKU-1");
    long caseInstance = openCase("ORD-SC2", "LATE_DELIVERY");
    assertThat(ProcessInstanceSelectors.byKey(caseInstance)).hasActiveElements("Task_CallCustomer");

    String caseId = support.latest(1).get(0).getCaseId();
    var call = support.requireOpenCall(caseId);
    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        supportProcess.completeCall(caseInstance, "Parcel is with the neighbour"));
    support.recordCall(call.getActionId(), "Parcel is with the neighbour");

    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .hasCompletedElements("Task_CallCustomer")
        .hasActiveElements("AdHoc_HandleCase") // empty, but waiting for the agent's next step
        .isActive();
  }

  // ---------- Support case Claude handles (AI Agent sub-process) ----------
  // No connectors runtime runs here: the test plays the AI Agent connector, the way it drives
  // the ad-hoc sub-process (activate the tools Claude called, then complete it with the answer).

  private static final String AI_AGENT_SUB_PROCESS = "io.camunda.agenticai:aiagent-job-worker:1";

  @Test
  void claudesToolsRunAndItsAnswerClosesTheCase() {
    startOrder("ORD-AI1", 50.0, "STANDARD", "VISA", "SKU-1");
    org.awaitility.Awaitility.await().untilAsserted(() ->
        Assertions.assertThat(orders.get("ORD-AI1").getTransactionId()).isNotNull()); // paid
    var c = support.open("ORD-AI1", "LATE_DELIVERY", "A week late", com.example.orders.support.SupportCaseEntity.CLAUDE);
    long caseInstance = supportProcess.start(c, List.of());
    support.attachProcess(c.getCaseId(), caseInstance);
    assertThat(ProcessInstanceSelectors.byKey(caseInstance)).hasActiveElements("AdHoc_ClaudeHandlesCase");

    // Claude's first turn: two tools at once
    var turn1 = agentJob();
    client.newCompleteCommand(turn1).withResult(r -> r.forAdHocSubProcess()
        .activateElement("Task_LookUpCase").variables(toolCall("call-1", "Task_LookUpCase", Map.of()))
        .activateElement("Task_GiftCard").variables(toolCall("call-2", "Task_GiftCard",
            Map.of("amount", 10, "reason", "Sorry for the delay"))))
        .send().join();

    // Its second turn sees both results, each from its own tool's scope
    var turn2 = agentJob();
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> results = (List<Map<String, Object>>) turn2.getVariablesAsMap().get("toolCallResults");
    Assertions.assertThat(results).extracting(m -> m.get("id")).containsExactlyInAnyOrder("call-1", "call-2");
    Assertions.assertThat(results).filteredOn(m -> "call-2".equals(m.get("id"))).singleElement()
        .satisfies(m -> Assertions.assertThat(m.get("content")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("status", "DONE"));
    Assertions.assertThat(results).filteredOn(m -> "call-1".equals(m.get("id"))).singleElement()
        .satisfies(m -> Assertions.assertThat(m.get("content")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("orderId", "ORD-AI1"));

    // Claude answers without a tool call: the connector completes the sub-process
    client.newCompleteCommand(turn2)
        .variables(Map.of("agent", Map.of("responseText", "Sorry for the delay: we sent you a 10 EUR gift card.")))
        .withResult(r -> r.forAdHocSubProcess().completionConditionFulfilled(true))
        .send().join();

    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .isCompleted()
        .hasCompletedElements("Task_LookUpCase", "Task_GiftCard", "Task_RecordResolution", "End_CaseClosed");
    var closed = support.get(c.getCaseId());
    Assertions.assertThat(closed.getStatus()).isEqualTo("CLOSED");
    Assertions.assertThat(closed.getResolution()).isEqualTo("Sorry for the delay: we sent you a 10 EUR gift card.");
    Assertions.assertThat(support.actions(c.getCaseId())).extracting(a -> a.getKind() + " " + a.getStatus())
        .containsExactlyInAnyOrder("GIFT_CARD DONE", "CLOSE DONE");
  }

  @Test
  void whenClaudeCantRunAPersonGetsTheCase() {
    startOrder("ORD-AI2", 50.0, "STANDARD", "VISA", "SKU-1");
    var c = support.open("ORD-AI2", "OTHER", "Question", com.example.orders.support.SupportCaseEntity.CLAUDE);
    long caseInstance = supportProcess.start(c, List.of());
    support.attachProcess(c.getCaseId(), caseInstance);

    // What the connector's errorExpression throws when the API key is missing
    client.newThrowErrorCommand(agentJob()).errorCode("AI_UNAVAILABLE").errorMessage("No API key").send().join();

    assertThat(ProcessInstanceSelectors.byKey(caseInstance))
        .isCompleted()
        .hasCompletedElements("Boundary_AiUnavailable", "Task_HandOver", "End_HandedOver");
    var handed = support.get(c.getCaseId());
    Assertions.assertThat(handed.getHandler()).isEqualTo("PERSON");
    Assertions.assertThat(handed.getProcessInstanceKey()).isNotEqualTo(caseInstance);
    assertThat(ProcessInstanceSelectors.byKey(handed.getProcessInstanceKey()))
        .isActive().hasActiveElements("AdHoc_HandleCase");
  }

  /** The AI Agent connector's next job (waits until the engine has created it). */
  private io.camunda.client.api.response.ActivatedJob agentJob() {
    return org.awaitility.Awaitility.await().until(() -> client.newActivateJobsCommand()
        .jobType(AI_AGENT_SUB_PROCESS).maxJobsToActivate(1).send().join().getJobs(), jobs -> !jobs.isEmpty())
        .get(0);
  }

  /** The local variables the connector gives a tool it activates. */
  private static Map<String, Object> toolCall(String id, String name, Map<String, Object> arguments) {
    Map<String, Object> call = new java.util.HashMap<>(arguments);
    call.put("_meta", Map.of("id", id, "name", name));
    return Map.of("toolCall", call, "toolCallResult", "");
  }

  /** Like POST /orders/{id}/support-cases. */
  private long openCase(String orderId, String topic) {
    var c = support.open(orderId, topic, "Test complaint");
    long key = supportProcess.start(c, com.example.orders.support.SupportCaseService.initialSteps(topic));
    support.attachProcess(c.getCaseId(), key);
    return key;
  }

  /** Like POST /support-cases/{id}/steps (retried: Camunda's search data may lag). */
  private String startStep(String caseId, String kind, java.math.BigDecimal amount, String note) {
    var action = support.request(caseId, kind, amount, note);
    Map<String, Object> variables = new java.util.HashMap<>();
    variables.put("actionId", action.getActionId());
    if (action.getAmount() != null) {
      variables.put("amount", action.getAmount());
    }
    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        supportProcess.activate(support.get(caseId).getProcessInstanceKey(), kind, variables));
    return action.getActionId();
  }

  // ---------- Four-eyes approval (sequential multi-instance, task listener) ----------

  @Test
  void veryLargeOrderNeedsTwoDifferentApprovers() {
    ProcessInstanceEvent instance = startOrder("ORD-4E1", 12000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder").hasVariable("approvalRounds", List.of(1, 2));
    long key = instance.getProcessInstanceKey();

    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        orderProcess.decideApproval(key, true, "Round 1", "anna"));

    // The same person can't decide round 2: the task listener denies the completion
    org.awaitility.Awaitility.await().untilAsserted(() ->
        Assertions.assertThatThrownBy(() -> orderProcess.decideApproval(key, true, null, "Anna"))
            .isInstanceOf(com.example.orders.order.OrderConflictException.class)
            .hasMessageContaining("four-eyes rule"));
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder").hasNotActivatedElements("Task_ChargeCard");

    orderProcess.decideApproval(key, true, "Round 2", "bob");
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-4E1").getApprovalDecidedBy()).containsValues("anna", "bob");
  }

  @Test
  void rejectionInTheFirstRoundEndsTheFourEyesApproval() {
    ProcessInstanceEvent instance = startOrder("ORD-4E2", 12000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
        orderProcess.decideApproval(instance.getProcessInstanceKey(), false, "Too risky", "anna"));

    assertThat(instance) // completion condition "approved = false": no second round
        .isCompleted()
        .hasCompletedElements("End_Rejected");
    Assertions.assertThat(orders.get("ORD-4E2").getApprovalDecidedBy()).containsOnlyKeys(1);
  }

  // ---------- Fraud checks (inclusive gateway, terminate end event) ----------

  @Test
  void smallVipOrderNeedsNoFraudCheck() {
    ProcessInstanceEvent instance = startOrder("ORD-FR1", 100.0, "VIP", "VISA", "SKU-1");

    assertThat(instance)
        .hasCompletedElements("Gateway_FraudSplit", "Gateway_FraudJoin", "SubProcess_FraudChecks")
        .hasNotActivatedElements("Task_CheckEmail", "Task_CheckVelocity", "Task_CheckGiftCard")
        .hasActiveElements("CallActivity_ShipAndDeliver");
  }

  @Test
  void oneRedFlagSendsEvenASmallOrderToApproval() {
    ProcessInstanceEvent instance = startOrderAs("ORD-FR2", "sam@mailinator.com", 100.0, "STANDARD");

    assertThat(instance)
        .hasCompletedElements("Task_CheckEmail", "SubProcess_FraudChecks")
        .hasNotActivatedElements("Task_CheckVelocity", "Task_CheckGiftCard", "End_Blocklisted") // under 500 EUR
        .hasVariable("needsApproval", true)
        .hasActiveElements("UserTask_ApproveOrder");
    Assertions.assertThat(orders.get("ORD-FR2").getFraudChecks()).singleElement()
        .satisfies(c -> Assertions.assertThat(c.flagged()).isTrue());
  }

  @Test
  void blocklistedAddressStopsTheChecksAndBlocksTheOrder() {
    ProcessInstanceEvent instance = startOrderAs("ORD-FR3", "sam@blocked.test", 800.0, "STANDARD");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("End_Blocklisted", "Event_UndoBlocked", "Task_NotifyBlocked", "End_Blocked")
        .hasNotActivatedElements("Task_DecideApproval", "Task_ChargeCard");
    Assertions.assertThat(orders.get("ORD-FR3").getStatus()).isEqualTo(OrderStatus.REJECTED);
    Assertions.assertThat(orders.get("ORD-FR3").getLastNotification()).isEqualTo("ORDER_BLOCKED");
    Assertions.assertThat(inventory.reservations("ORD-FR3"))
        .allSatisfy(r -> Assertions.assertThat(r.status().name()).isEqualTo("RELEASED")); // compensated
  }

  private ProcessInstanceEvent startOrderAs(String orderId, String email, double amount, String tier) {
    Map<String, Object> variables = orderVariables(orderId, amount, tier, "VISA", null,
        List.of(new OrderItem("SKU-1", 1)));
    variables.put("customerEmail", email);
    return client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(variables)
        .send()
        .join();
  }

  // ---------- Approval deadlines (defaults: remind every 2 min, hand over after 5 min) ----------

  @Test
  void undecidedApprovalRemindsTheApproversThenGoesToTheManagers() {
    ProcessInstanceEvent instance = startOrder("ORD-AP1", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");
    Assertions.assertThat(orders.get("ORD-AP1").getApprovalGroup()).isEqualTo("approvers");
    Assertions.assertThat(orders.get("ORD-AP1").getApprovalDueAt()).isNotNull();

    processTestContext.increaseTime(Duration.ofMinutes(3)); // first reminder (after 2 min)
    assertThat(instance)
        .hasCompletedElements("Task_RemindApprovers")
        .hasNotActivatedElements("Task_EscalateApproval")
        .hasActiveElements("UserTask_ApproveOrder"); // non-interrupting: the task stays open

    processTestContext.increaseTime(Duration.ofMinutes(3)); // past the 5-minute deadline
    assertThat(instance).hasCompletedElements("Task_EscalateApproval", "End_HandedOver");

    org.awaitility.Awaitility.await().untilAsserted(() -> {
      var task = client.newUserTaskSearchRequest()
          .filter(f -> f.processInstanceKey(instance.getProcessInstanceKey()).elementId("UserTask_ApproveOrder"))
          .send().join().items().getFirst();
      Assertions.assertThat(task.getCandidateGroups()).containsExactly("managers");
      Assertions.assertThat(task.getPriority()).isEqualTo(90);
    });
    Assertions.assertThat(orders.get("ORD-AP1").getApprovalGroup()).isEqualTo("managers");
    Assertions.assertThat(orders.get("ORD-AP1").getApprovalReminders()).isGreaterThanOrEqualTo(1);

    // A manager decides: same task, same form
    processTestContext.completeUserTask("UserTask_ApproveOrder", Map.of("approved", true));
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
  }

  @Test
  void approvalDecidedInTimeCancelsTheReminderAndTheHandOver() {
    ProcessInstanceEvent instance = startOrder("ORD-AP2", 5000.0, "STANDARD", "VISA", "SKU-1");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");

    processTestContext.completeUserTask("UserTask_ApproveOrder", Map.of("approved", true));
    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");

    processTestContext.increaseTime(Duration.ofMinutes(6)); // past every approval timer
    assertThat(instance).hasNotActivatedElements("Task_RemindApprovers", "Task_EscalateApproval");
    Assertions.assertThat(orders.get("ORD-AP2").getApprovalEscalatedAt()).isNull();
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

  // ---------- Inventory ----------

  @Test
  void shippedOrderUsesUpItsStock() {
    inventory.save("T-SHIP", "Test product", 10, 0, 0);
    ProcessInstanceEvent instance = startOrder("ORD-20", 50.0, "STANDARD", "VISA", "T-SHIP");

    assertThat(instance).hasActiveElements("CallActivity_ShipAndDeliver");
    org.awaitility.Awaitility.await().untilAsserted(() ->
        Assertions.assertThat(inventory.reservations("ORD-20"))
            .extracting(InventoryService.ReservationView::status)
            .containsExactly(StockReservationEntity.Status.COMMITTED));
    Assertions.assertThat(inventory.product("T-SHIP").stock()).isEqualTo(9);
  }

  @Test
  void outOfStockOrderPutsTheOtherItemsBack() {
    inventory.save("T-OOS", "Test product", 10, 0, 0);
    ProcessInstanceEvent instance = startOrder("ORD-21", 50.0, "STANDARD", "VISA", "T-OOS", "OOS-42");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Event_ReleaseNoStock", "Task_ReleaseStock", "End_OutOfStock");
    Assertions.assertThat(inventory.product("T-OOS").stock()).isEqualTo(10);
  }

  @Test
  void rejectedOrderPutsItsStockBack() {
    inventory.save("T-REJ", "Test product", 10, 0, 0);
    ProcessInstanceEvent instance = startOrder("ORD-22", 5000.0, "STANDARD", "VISA", "T-REJ");
    assertThat(instance).hasActiveElements("UserTask_ApproveOrder");
    Assertions.assertThat(inventory.product("T-REJ").stock()).isEqualTo(9);

    processTestContext.completeUserTask("UserTask_ApproveOrder", Map.of("approved", false));

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Event_ReleaseRejected", "Task_ReleaseStock", "End_Rejected");
    Assertions.assertThat(inventory.product("T-REJ").stock()).isEqualTo(10);
  }

  @Test
  void lowStockStartsOneRestockThatRefillsTheShelf() {
    inventory.save("T-LOW", "Test product", 3, 2, 10);

    startOrder("ORD-23", 50.0, "STANDARD", "VISA", "T-LOW"); // 2 left = reorder level
    restockTrigger.requestRestock("T-LOW", "manual");       // duplicate while one runs: ignored

    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .hasActiveElements("Timer_SupplierDelivery");
    processTestContext.increaseTime(Duration.ofMinutes(1)); // supplier delivers

    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .isCompleted()
        .hasCompletedElements("Task_AddStock", "End_Restocked");
    Assertions.assertThat(inventory.product("T-LOW").stock()).isEqualTo(12);
    Assertions.assertThat(inventory.product("T-LOW").restockRequested()).isFalse();
  }

  @Test
  void discontinuedProductIsNotReordered() {
    inventory.save("T-OLD", "Old product", 0, 0, 0);
    restockTrigger.requestRestock("T-OLD", "manual");

    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .isCompleted()
        .hasCompletedElements("Boundary_NotReorderable", "End_NotReordered");
  }

  // ---------- Supplier quotes ----------

  @Test
  void restockAsksEverySupplierAndOrdersTheCheapestWhenNobodyWaits() {
    inventory.save("T-RFQ1", "Test product", 5, 2, 10);
    restockTrigger.requestRestock("T-RFQ1", "manual");

    // ACME and Bolt answer within 4 s: 2 quotes are enough, Cargo's instance is cancelled
    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .hasActiveElements("Timer_SupplierDelivery")
        .hasCompletedElements("Task_CollectQuotes", "Task_ChooseStrategy", "Task_PickQuote", "Task_CreatePurchaseOrder")
        .hasNotActivatedElements("Timer_QuoteDeadline")
        .hasVariable("choice", Map.of("strategy", "CHEAPEST", "reason", "Nobody is waiting: lowest price"));
    var rfq = quotes.latest("T-RFQ1", 1).get(0);
    Assertions.assertThat(rfq.chosenSupplier()).isEqualTo("ACME");
    Assertions.assertThat(rfq.quotes()).extracting(com.example.orders.suppliers.QuoteService.QuoteView::status)
        .containsExactly("ACCEPTED", "NOT_CHOSEN", "NO_ANSWER"); // ACME, BOLT, CARGO
  }

  @Test
  void atTheQuoteDeadlineTheRestockGoesOnWithTheQuotesThatArrived() {
    supplierSimulator.setEnabled(false); // we answer as the supplier
    try {
      inventory.save("T-RFQ2", "Test product", 5, 2, 10);
      restockTrigger.requestRestock("T-RFQ2", "manual");
      assertThat(ProcessInstanceSelectors.byProcessId("restock-process")).hasActiveElements("Event_QuoteReceived");
      String rfqId = quotes.latest("T-RFQ2", 1).get(0).rfqId();

      supplierPortal.answer(rfqId, "CARGO", new java.math.BigDecimal("3.50"), Duration.ofSeconds(30));
      processTestContext.increaseTime(Duration.ofSeconds(20)); // past the 15 s quote deadline

      assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
          .hasCompletedElements("Timer_QuoteDeadline", "Task_CreatePurchaseOrder")
          .hasActiveElements("Timer_SupplierDelivery")
          .hasVariable("choice", Map.of("strategy", "CHEAPEST", "reason", "Only one supplier answered in time"));
      Assertions.assertThat(quotes.rfq(rfqId).chosenSupplier()).isEqualTo("CARGO");
    } finally {
      supplierSimulator.setEnabled(true);
    }
  }

  @Test
  void noQuoteInTimeEndsTheRestockSoTheNextOrderCanTryAgain() {
    supplierSimulator.setEnabled(false);
    try {
      inventory.save("T-RFQ3", "Test product", 5, 2, 10);
      inventory.requestRestock("T-RFQ3");
      restockTrigger.requestRestock("T-RFQ3", "manual");
      assertThat(ProcessInstanceSelectors.byProcessId("restock-process")).hasActiveElements("Event_QuoteReceived");

      processTestContext.increaseTime(Duration.ofSeconds(20));

      assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
          .isCompleted()
          .hasCompletedElements("Task_NoQuote", "End_NoQuote")
          .hasNotActivatedElements("Task_CreatePurchaseOrder");
      Assertions.assertThat(inventory.product("T-RFQ3").restockRequested()).isFalse();
    } finally {
      supplierSimulator.setEnabled(true);
    }
  }

  // ---------- Back-orders ----------

  @Test
  void backorderedOrderContinuesWhenTheRestockArrives() {
    inventory.save("T-BO1", "Test product", 0, 0, 5);
    ProcessInstanceEvent instance = startOrder("ORD-BO1", 50.0, "STANDARD", "VISA", "T-BO1");

    assertThat(instance)
        .hasActiveElements("Gateway_WaitForStock")
        .hasCompletedElements("Task_PlaceBackorder", "Task_NotifyBackordered")
        .hasNotActivatedElements("Event_ReleaseNoStock");
    Assertions.assertThat(orders.get("ORD-BO1").getBackorderSkus()).containsExactly("T-BO1");
    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .hasActiveElements("Timer_SupplierDelivery");

    processTestContext.increaseTime(Duration.ofMinutes(1)); // supplier delivers 5

    assertThat(ProcessInstanceSelectors.byProcessId("restock-process"))
        .isCompleted()
        .hasCompletedElements("Task_FindBackorders", "Task_WakeBackorders", "End_Restocked");
    assertThat(instance)
        .hasCompletedElements("Event_StockArrived", "Task_ResumeBackorder")
        .hasActiveElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-BO1").isWaitingForStock()).isFalse();
    Assertions.assertThat(inventory.product("T-BO1").stock()).isEqualTo(4);
  }

  @Test
  void backorderIsCancelledWhenTheStockDoesNotComeInTime() {
    inventory.save("T-BO2", "Test product", 0, 0, 5);
    inventory.save("T-BO2-OK", "Test product", 10, 0, 0);
    ProcessInstanceEvent instance = client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(orderVariables("ORD-BO2", 50.0, "STANDARD", "VISA", null,
            List.of(new OrderItem("T-BO2-OK", 1), new OrderItem("T-BO2", 50)))) // a delivery brings 5
        .send()
        .join();
    assertThat(instance).hasActiveElements("Gateway_WaitForStock");
    Assertions.assertThat(inventory.product("T-BO2-OK").stock()).isEqualTo(9); // held while waiting

    processTestContext.increaseTime(Duration.ofDays(8)); // past the 7-day deadline

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Timer_BackorderDeadline", "Event_ReleaseNoStock", "Task_NotifyOutOfStock",
            "End_OutOfStock");
    Assertions.assertThat(orders.get("ORD-BO2").getStatus()).isEqualTo(OrderStatus.CANCELLED_NO_STOCK);
    Assertions.assertThat(inventory.product("T-BO2-OK").stock()).isEqualTo(10);
  }

  @Test
  void customerCanCancelWhileTheOrderWaitsForStock() {
    inventory.save("T-BO3", "Test product", 0, 0, 5);
    inventory.save("T-BO3-OK", "Test product", 10, 0, 0);
    ProcessInstanceEvent instance = startOrder("ORD-BO3", 50.0, "STANDARD", "VISA", "T-BO3-OK", "T-BO3");
    assertThat(instance).hasActiveElements("Gateway_WaitForStock");

    cancel("ORD-BO3");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("End_CancelledByCustomer");
    Assertions.assertThat(orders.get("ORD-BO3").getStatus()).isEqualTo(OrderStatus.CANCELLED);
    Assertions.assertThat(orders.get("ORD-BO3").isWaitingForStock()).isFalse();
    Assertions.assertThat(inventory.product("T-BO3-OK").stock()).isEqualTo(10);
  }

  // ---------- Promotions ----------

  @Test
  void promoCodeLowersWhatTheCustomerPays() {
    inventory.save("T-PROMO1", "Test product", 10, 0, 0);
    promotions.save("T-HALF", "Half price", "PERCENT", BigDecimal.valueOf(50), BigDecimal.ZERO, null, 5, true);

    ProcessInstanceEvent instance = startOrderWithCode("ORD-40", 100.0, "STANDARD", "VISA", "T-HALF", "T-PROMO1");

    assertThat(instance)
        .hasCompletedElements("Task_FindPromotions", "Task_PriceOrder", "Task_ChargeCard")
        .hasActiveElements("CallActivity_ShipAndDeliver")
        .hasVariableNames("autoPromotions", "pricing", "total", "discount");
    Assertions.assertThat(orders.get("ORD-40").getAmountToPay()).isEqualByComparingTo("50.00");
    Assertions.assertThat(promotions.code("T-HALF").redemptions()).isEqualTo(1);
  }

  @Test
  void vipBundleGetsBothAutomaticPromotions() {
    inventory.save("T-PROMO2", "Test product", 20, 0, 0);
    Map<String, Object> variables = orderVariables("ORD-41", 200.0, "VIP", "VISA", null, List.of());
    variables.put("items", List.of(new OrderItem("T-PROMO2", 5)));
    ProcessInstanceEvent instance = client.newCreateInstanceCommand()
        .bpmnProcessId("order-process").latestVersion().variables(variables).send().join();

    assertThat(instance).hasCompletedElements("Task_PriceOrder");
    // DMN (COLLECT): VIP 10% + 5 or more items 15 EUR = 20 + 15
    Assertions.assertThat(orders.get("ORD-41").getDiscount()).isEqualByComparingTo("35.00");
    Assertions.assertThat(orders.get("ORD-41").getAmountToPay()).isEqualByComparingTo("165.00");
  }

  @Test
  void failedOrderGivesThePromoCodeBack() {
    promotions.save("T-ONCE", "Once", "FIXED", BigDecimal.valueOf(5), BigDecimal.ZERO, null, 1, true);

    ProcessInstanceEvent instance = startOrderWithCode("ORD-42", 50.0, "STANDARD", "VISA", "T-ONCE", "OOS-42");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_PriceOrder", "Event_ReleaseNoStock", "Task_ReleasePromoCode", "End_OutOfStock");
    Assertions.assertThat(promotions.code("T-ONCE").redemptions()).isZero();
  }

  // ---------- Returns ----------

  @Test
  void acceptedReturnIsRefundedAndGoesBackInStock() {
    String returnId = deliveredOrderWithReturn("ORD-30", "T-RET1");
    Assertions.assertThat(inventory.product("T-RET1").stock()).isEqualTo(9);

    returnProcess.itemReceived(returnId);
    assertThat(ProcessInstanceSelectors.byProcessId("return-process")).hasActiveElements("UserTask_InspectReturn");
    processTestContext.completeUserTask("UserTask_InspectReturn",
        Map.of("accepted", true, "condition", "AS_NEW", "inspectionNote", ""));

    assertThat(ProcessInstanceSelectors.byProcessId("return-process"))
        .isCompleted()
        .hasCompletedElements("Task_RefundReturn", "Task_ReturnToStock", "Task_NotifyRefunded", "End_Refunded")
        .hasVariableNames("refundId", "refundAmount");
    ReturnEntity done = returns.get(returnId);
    Assertions.assertThat(done.getStatus()).isEqualTo(ReturnStatus.REFUNDED);
    Assertions.assertThat(done.isRestocked()).isTrue();
    Assertions.assertThat(inventory.product("T-RET1").stock()).isEqualTo(10);
  }

  @Test
  void damagedReturnIsRefundedButNotRestocked() {
    String returnId = deliveredOrderWithReturn("ORD-31", "T-RET2");

    returnProcess.itemReceived(returnId);
    assertThat(ProcessInstanceSelectors.byProcessId("return-process")).hasActiveElements("UserTask_InspectReturn");
    processTestContext.completeUserTask("UserTask_InspectReturn",
        Map.of("accepted", true, "condition", "DAMAGED", "inspectionNote", "Cracked case"));

    assertThat(ProcessInstanceSelectors.byProcessId("return-process"))
        .isCompleted()
        .hasCompletedElements("Task_RefundReturn", "End_Refunded")
        .hasNotActivatedElements("Task_ReturnToStock");
    Assertions.assertThat(returns.get(returnId).getRefundId()).isNotNull();
    Assertions.assertThat(inventory.product("T-RET2").stock()).isEqualTo(9);
  }

  @Test
  void rejectedReturnIsNotRefunded() {
    String returnId = deliveredOrderWithReturn("ORD-32", "T-RET3");

    returnProcess.itemReceived(returnId);
    assertThat(ProcessInstanceSelectors.byProcessId("return-process")).hasActiveElements("UserTask_InspectReturn");
    processTestContext.completeUserTask("UserTask_InspectReturn",
        Map.of("accepted", false, "condition", "USED", "inspectionNote", "Worn for weeks"));

    assertThat(ProcessInstanceSelectors.byProcessId("return-process"))
        .isCompleted()
        .hasCompletedElements("Task_NotifyRejected", "End_Rejected")
        .hasNotActivatedElements("Task_RefundReturn");
    Assertions.assertThat(returns.get(returnId).getStatus()).isEqualTo(ReturnStatus.REJECTED);
    Assertions.assertThat(returns.get(returnId).getInspectionNote()).isEqualTo("Worn for weeks");
  }

  @Test
  void returnExpiresWhenTheItemIsNotSentBack() {
    String returnId = deliveredOrderWithReturn("ORD-33", "T-RET4");

    processTestContext.increaseTime(Duration.ofDays(15)); // deadline is 14 days

    assertThat(ProcessInstanceSelectors.byProcessId("return-process"))
        .isCompleted()
        .hasCompletedElements("Timer_ReturnDeadline", "Task_NotifyExpired", "End_Expired")
        .hasNotActivatedElements("UserTask_InspectReturn");
    Assertions.assertThat(returns.get(returnId).getStatus()).isEqualTo(ReturnStatus.EXPIRED);
  }

  // ---------- Product recall ----------

  @Test
  void recallStopsRunningOrdersWithTheSkuAndOffersDeliveredOnesAFreeReturn() {
    inventory.save("T-RC", "Recalled product", 10, 0, 0);
    inventory.save("T-KEEP", "Other product", 10, 0, 0);
    ProcessInstanceEvent delivered = startOrder("ORD-50", 50.0, "VIP", "VISA", "T-RC");
    assertThat(delivered).hasActiveElements("CallActivity_ShipAndDeliver");
    confirmDelivery("ORD-50");
    assertThat(delivered).isCompleted().hasCompletedElements("End_Completed");
    ProcessInstanceEvent onItsWay = startOrder("ORD-51", 50.0, "STANDARD", "VISA", "T-RC", "T-KEEP");
    assertThat(onItsWay).hasActiveElements("CallActivity_ShipAndDeliver");
    ProcessInstanceEvent other = startOrder("ORD-52", 5000.0, "STANDARD", "VISA", "T-KEEP");
    assertThat(other).hasActiveElements("UserTask_ApproveOrder");

    RecallEntity recall = recalls.create("T-RC", "Overheats");
    recalls.attachProcess(recall.getRecallId(), recallProcess.start(recall));

    assertThat(ProcessInstanceSelectors.byProcessId("recall-process"))
        .isCompleted()
        .hasCompletedElements("Task_QuarantineStock", "Event_BroadcastRecall", "Task_FindDeliveredOrders",
            "Task_NotifyDeliveredCustomer", "Task_CloseRecall", "End_RecallDone");
    // The signal reached both running orders; only the one with the SKU stopped
    assertThat(onItsWay)
        .isCompleted()
        .hasCompletedElements("StartEvent_ProductRecalled", "Event_KeepRecallDetails", "End_StopOrder",
            "StartEvent_OrderRecalled", "Task_RefundPayment", "Task_NotifyRecalled", "End_StoppedByRecall")
        .hasTerminatedElements("CallActivity_ShipAndDeliver");
    assertThat(other)
        .isActive()
        .hasCompletedElements("StartEvent_ProductRecalled", "End_NotAffected")
        .hasActiveElements("UserTask_ApproveOrder");

    Assertions.assertThat(orders.get("ORD-51").getStatus()).isEqualTo(OrderStatus.CANCELLED);
    Assertions.assertThat(orders.get("ORD-51").getRecalledSku()).isEqualTo("T-RC");
    Assertions.assertThat(orders.get("ORD-51").getRefundId()).isNotNull();
    Assertions.assertThat(orders.get("ORD-52").getRecalledSku()).isNull();
    Assertions.assertThat(inventory.product("T-RC").stock()).isZero();
    Assertions.assertThat(inventory.product("T-RC").quarantined()).isEqualTo(8); // 10 - 2 shipped
    List<ReturnEntity> freeReturns = returns.forOrder("ORD-50");
    Assertions.assertThat(freeReturns).hasSize(1);
    Assertions.assertThat(freeReturns.get(0).getReason()).isEqualTo(ReturnService.RECALL_REASON);
    Assertions.assertThat(freeReturns.get(0).getProcessInstanceKey()).isNotNull();
    Assertions.assertThat(recalls.recall(recall.getRecallId()).stoppedOrders()).containsExactly("ORD-51");
  }

  @Test
  void subscriptionPlacesAnOrderEveryIntervalUntilTheLastOne() {
    inventory.save("T-SUB", "Coffee beans", 20, 0, 0);
    String id = subscribe("T-SUB", 2);
    var instance = ProcessInstanceSelectors.byProcessId("subscription-process");

    // The first order starts right away, as a child instance of order-process
    assertThat(instance).hasCompletedElements("Task_PrepareOrder").hasActiveElements("CallActivity_PlaceOrder");
    confirmDelivery(id + "-1");
    assertThat(instance).hasCompletedElements("Task_RecordDelivery").hasActiveElements("Gateway_WaitForNext");
    Assertions.assertThat(orders.get(id + "-1").getStatus()).isEqualTo(OrderStatus.COMPLETED);
    Assertions.assertThat(orders.get(id + "-1").getSource()).isEqualTo("subscription");

    processTestContext.increaseTime(Duration.ofDays(8)); // the weekly timer fires
    assertThat(instance).hasCompletedElements("Timer_NextDelivery").hasActiveElements("CallActivity_PlaceOrder");
    confirmDelivery(id + "-2");

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_NotifyCompleted", "End_Completed")
        .hasNotActivatedElements("Task_NotifyStopped", "Task_NotifyCancelled");
    var s = subscriptions.subscription(id);
    Assertions.assertThat(s.status()).isEqualTo(SubscriptionStatus.COMPLETED);
    Assertions.assertThat(s.ordersDelivered()).isEqualTo(2);
    Assertions.assertThat(inventory.product("T-SUB").stock()).isEqualTo(18);
  }

  @Test
  void subscriptionCanBeSkippedPausedResumedAndCancelledByMessage() {
    inventory.save("T-SUB2", "Tea", 20, 0, 0);
    String id = subscribe("T-SUB2", null);
    var instance = ProcessInstanceSelectors.byProcessId("subscription-process");
    assertThat(instance).hasActiveElements("CallActivity_PlaceOrder");
    confirmDelivery(id + "-1");
    assertThat(instance).hasActiveElements("Gateway_WaitForNext");
    Instant planned = subscriptions.get(id).getNextDeliveryAt();

    request(id, SubscriptionStatus.SKIP);
    assertThat(instance).hasCompletedElements("Message_SkipRequested", "Task_SkipDelivery")
        .hasActiveElements("Gateway_WaitForNext");
    Assertions.assertThat(subscriptions.get(id).getNextDeliveryAt()).isEqualTo(planned.plus(Duration.ofDays(7)));

    request(id, SubscriptionStatus.PAUSE);
    assertThat(instance).hasCompletedElements("Task_PauseSubscription").hasActiveElements("Gateway_WaitWhilePaused");
    Assertions.assertThat(subscriptions.get(id).getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
    processTestContext.increaseTime(Duration.ofDays(30)); // no timer waits while paused

    request(id, SubscriptionStatus.RESUME);
    assertThat(instance).hasCompletedElements("Task_ResumeSubscription").hasActiveElements("Gateway_WaitForNext");
    Assertions.assertThat(subscriptions.get(id).getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    Assertions.assertThat(subscriptions.get(id).getOrdersPlaced()).isEqualTo(1);

    request(id, SubscriptionStatus.CANCEL);
    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Message_CancelRequested", "Task_NotifyCancelled", "End_Cancelled");
    Assertions.assertThat(subscriptions.get(id).getStatus()).isEqualTo(SubscriptionStatus.CANCELLED);
  }

  @Test
  void giftCardPaysPartAndTheCardTheRest() {
    String code = giftCards.issue(30, null).getCode();
    ProcessInstanceEvent instance = startOrderWithGiftCard("ORD-60", 80.0, "VISA", code);

    assertThat(instance)
        .hasCompletedElements("Task_RedeemGiftCard", "Task_ChargeCard")
        .hasActiveElements("CallActivity_ShipAndDeliver")
        .hasVariable("cardAmount", 50.0);
    Assertions.assertThat(orders.get("ORD-60").getGiftCardAmount()).isEqualByComparingTo("30");
    Assertions.assertThat(orders.get("ORD-60").getTransactionId()).isNotNull();
    Assertions.assertThat(giftCards.giftCard(code).balance()).isEqualByComparingTo("0");
  }

  @Test
  void giftCardThatCoversEverythingSkipsTheCardCharge() {
    String code = giftCards.issue(100, null).getCode();
    ProcessInstanceEvent instance = startOrderWithGiftCard("ORD-61", 40.0, "DECLINED-CARD", code);

    assertThat(instance)
        .hasCompletedElements("Task_RedeemGiftCard", "Gateway_JoinPaid")
        .hasNotActivatedElements("Task_ChargeCard")
        .hasActiveElements("CallActivity_ShipAndDeliver");
    Assertions.assertThat(orders.get("ORD-61").getStatus()).isEqualTo(OrderStatus.SHIPPED);
    Assertions.assertThat(giftCards.giftCard(code).balance()).isEqualByComparingTo("60");

    cancel("ORD-61"); // compensation gives the gift card balance back; there's no card charge to refund
    assertThat(instance).isCompleted().hasCompletedElements("Task_RestoreGiftCard", "Task_NotifyCancelled")
        .hasNotActivatedElements("Task_RefundPayment");
    Assertions.assertThat(giftCards.giftCard(code).balance()).isEqualByComparingTo("100");
  }

  @Test
  void declinedCardGivesTheGiftCardBalanceBack() {
    String code = giftCards.issue(20, null).getCode();
    ProcessInstanceEvent instance = startOrderWithGiftCard("ORD-62", 70.0, "DECLINED-CARD", code);

    assertThat(instance)
        .isCompleted()
        .hasCompletedElements("Task_RedeemGiftCard", "Task_RestoreGiftCard", "End_PaymentFailed");
    Assertions.assertThat(orders.get("ORD-62").getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
    Assertions.assertThat(giftCards.giftCard(code).balance()).isEqualByComparingTo("20");
  }

  private ProcessInstanceEvent startOrderWithGiftCard(String orderId, double amount, String paymentMethod,
      String giftCardCode) {
    Map<String, Object> variables = orderVariables(orderId, amount, "VIP", paymentMethod, null,
        List.of(new OrderItem("SKU-1", 1)));
    variables.put("giftCardCode", giftCardCode);
    return client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(variables)
        .send()
        .join();
  }

  private String subscribe(String sku, Integer deliveries) {
    List<OrderItem> items = List.of(new OrderItem(sku, 1));
    SubscriptionEntity s = subscriptions.create("subscriber@example.com", "VIP", items, 40.0, "VISA", "P7D",
        deliveries);
    subscriptions.attachProcess(s.getSubscriptionId(), subscriptionProcess.start(s, items));
    return s.getSubscriptionId();
  }

  private void request(String subscriptionId, String action) {
    subscriptions.requestAction(subscriptionId, action);
    subscriptionProcess.request(subscriptionId, action);
  }

  /** Delivers an order of one unit of a new SKU, then opens a return and waits for its label. */
  private String deliveredOrderWithReturn(String orderId, String sku) {
    inventory.save(sku, "Test product", 10, 0, 0);
    ProcessInstanceEvent order = startOrder(orderId, 50.0, "VIP", "VISA", sku);
    assertThat(order).hasActiveElements("CallActivity_ShipAndDeliver");
    confirmDelivery(orderId);
    assertThat(order).isCompleted().hasCompletedElements("End_Completed");

    ReturnEntity ret = returns.open(orderId, "CHANGED_MIND", null);
    long key = returnProcess.start(ret, orders.get(orderId));
    returns.attachProcess(ret.getReturnId(), key);

    assertThat(ProcessInstanceSelectors.byProcessId("return-process"))
        .hasCompletedElements("Task_CreateReturnLabel", "Task_NotifyLabel")
        .hasActiveElements("Gateway_WaitForItem");
    Assertions.assertThat(returns.get(ret.getReturnId()).getStatus()).isEqualTo(ReturnStatus.AWAITING_ITEM);
    return ret.getReturnId();
  }

  private ProcessInstanceEvent startOrder(
      String orderId, double amount, String tier, String paymentMethod, String... skus) {
    return startOrderWithCode(orderId, amount, tier, paymentMethod, null, skus);
  }

  private ProcessInstanceEvent startOrderWithCode(
      String orderId, double amount, String tier, String paymentMethod, String promoCode, String... skus) {
    return client.newCreateInstanceCommand()
        .bpmnProcessId("order-process")
        .latestVersion()
        .variables(orderVariables(orderId, amount, tier, paymentMethod, promoCode,
            Arrays.stream(skus).map(sku -> new OrderItem(sku, 1)).toList()))
        .send()
        .join();
  }

  private Map<String, Object> orderVariables(String orderId, double amount, String tier,
      String paymentMethod, String promoCode, List<OrderItem> items) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("orderId", orderId);
    variables.put("orderSource", "test");
    variables.put("customerEmail", "customer@example.com");
    variables.put("customerTier", tier);
    variables.put("amount", amount);
    variables.put("items", items);
    variables.put("paymentMethod", paymentMethod);
    variables.put("simulateShippingOutage", false);
    variables.put("promoCode", promoCode);
    return variables;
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
