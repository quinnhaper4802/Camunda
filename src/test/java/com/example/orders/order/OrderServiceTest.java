package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Order database logic against an in-memory H2 database. */
@DataJpaTest
@Import(OrderService.class)
class OrderServiceTest {

  @Autowired private OrderService service;
  @Autowired private OrderRepository repository;

  /**
   * POST /orders saves the process instance key while the "register-order" job saves it too.
   * Both writes at the same moment must succeed (no optimistic locking failure, no retry).
   */
  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED) // real commits, like the app
  void apiAndWorkerCanRegisterTheSameOrderAtTheSameTime() throws Exception {
    List<String> ids = new ArrayList<>();
    try {
      for (int round = 0; round < 25; round++) {
        String id = "ORD-RACE-" + round;
        ids.add(id);
        service.register(id, null, "api", "ana@example.com", "STANDARD", 10.0);

        CountDownLatch start = new CountDownLatch(1);
        CompletableFuture<?> api = CompletableFuture.runAsync(() -> {
          await(start);
          service.register(id, 7L, "api", "ana@example.com", "STANDARD", 10.0);
        });
        CompletableFuture<?> worker = CompletableFuture.runAsync(() -> {
          await(start);
          service.register(id, 7L, "api", "ana@example.com", "STANDARD", 10.0);
        });
        start.countDown();
        CompletableFuture.allOf(api, worker).get(10, TimeUnit.SECONDS); // throws if either failed

        assertThat(service.get(id).getProcessInstanceKey()).isEqualTo(7L);
      }
    } finally {
      repository.deleteAllById(ids);
    }
  }

  @Test
  void statsCountEveryOrderAndTheRevenueOfCompletedOnes() {
    service.register("ORD-S1", 1L, "api", "a@example.com", "STANDARD", 100.0);
    service.recordPricing("ORD-S1", new BigDecimal("20.00"), new BigDecimal("80.00"), null, null, "");
    service.recordNotification("ORD-S1", "ORDER_COMPLETED", null);
    service.register("ORD-S2", 2L, "api", "b@example.com", "STANDARD", 50.0); // not priced yet
    service.recordNotification("ORD-S2", "ORDER_COMPLETED", null);
    service.register("ORD-S3", 3L, "api", "c@example.com", "STANDARD", 70.0);
    service.recordNotification("ORD-S3", "PAYMENT_FAILED", null);
    service.register("ORD-S4", 4L, "api", "d@example.com", "STANDARD", 30.0); // still running

    OrderStats stats = service.stats();

    assertThat(stats.total()).isEqualTo(4);
    assertThat(stats.completed()).isEqualTo(2);
    assertThat(stats.failed()).isEqualTo(1);
    assertThat(stats.running()).isEqualTo(1);
    assertThat(stats.revenue()).isEqualByComparingTo("130.00"); // 80 after discount + 50
    assertThat(stats.byStatus()).containsEntry(OrderStatus.PAYMENT_FAILED, 1L);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void registerIsIdempotentAndFillsInTheProcessInstanceKeyOnce() {
    service.register("ORD-1", null, "api", "ana@example.com", "STANDARD", 250.0);
    service.register("ORD-1", 11L, "api", "ana@example.com", "STANDARD", 250.0);
    OrderEntity order = service.register("ORD-1", 22L, "webhook", "other@example.com", "VIP", 1.0);

    assertThat(order.getProcessInstanceKey()).isEqualTo(11L);
    assertThat(order.getSource()).isEqualTo("api");
    assertThat(order.getAmount()).isEqualByComparingTo(new BigDecimal("250.00"));
    assertThat(order.getStatus()).isEqualTo(OrderStatus.RECEIVED);
    assertThat(service.latest(10)).hasSize(1);
  }

  @Test
  void unknownOrderThrowsNotFound() {
    assertThatThrownBy(() -> service.get("NOPE")).isInstanceOf(OrderNotFoundException.class);
  }

  @Test
  void paymentAndRefundAreRemembered() {
    service.register("ORD-2", 1L, "api", "a@example.com", "STANDARD", 80.0);
    assertThat(service.existingTransaction("ORD-2")).isEmpty();

    service.recordPayment("ORD-2", "TX-1");
    service.recordRefund("ORD-2", "RF-1");

    assertThat(service.existingTransaction("ORD-2")).contains("TX-1");
    assertThat(service.existingRefund("ORD-2")).contains("RF-1");
    assertThat(service.get("ORD-2").getStatus()).isEqualTo(OrderStatus.PAID);
  }

  @Test
  void notificationsMoveTheStatusAndShipmentNeverReopensAFinalOrder() {
    service.register("ORD-3", 1L, "api", "a@example.com", "STANDARD", 100.0);

    service.recordShipment("ORD-3", "TRK-1");
    assertThat(service.get("ORD-3").getStatus()).isEqualTo(OrderStatus.SHIPPED);

    service.recordNotification("ORD-3", "ORDER_COMPLETED", 108.456);
    OrderEntity order = service.get("ORD-3");
    assertThat(order.getStatus()).isEqualTo(OrderStatus.COMPLETED);
    assertThat(order.getAmountUsd()).isEqualByComparingTo(new BigDecimal("108.46"));
    assertThat(order.getLastNotification()).isEqualTo("ORDER_COMPLETED");

    service.recordShipment("ORD-3", "TRK-2"); // a late retry must not undo COMPLETED
    assertThat(service.get("ORD-3").getStatus()).isEqualTo(OrderStatus.COMPLETED);
  }

  @Test
  void updatesForUnknownOrdersAreSkipped() {
    service.recordPayment("GHOST", "TX-9");
    assertThat(service.latest(10)).isEmpty();
  }

  // ---------- Back-orders ----------

  @Test
  void backorderKeepsItsFirstDeadlineAndEndsWithTheOrder() {
    service.register("ORD-BO", null, "api", "ana@example.com", "STANDARD", 10.0);

    java.time.Instant first = service.recordBackorder("ORD-BO", List.of("A", "B", "A"), java.time.Duration.ofDays(7));
    assertThat(service.get("ORD-BO").getBackorderSkus()).containsExactly("A", "B");
    assertThat(service.waitingFor("A")).containsExactly("ORD-BO");
    assertThat(service.waitingFor("AB")).isEmpty(); // whole SKUs only

    service.clearBackorder("ORD-BO");               // stock arrived
    assertThat(service.waitingFor("A")).isEmpty();
    java.time.Instant again = service.recordBackorder("ORD-BO", List.of("B"), java.time.Duration.ofDays(30));
    assertThat(again).isEqualTo(first);              // waiting again doesn't move the deadline
    assertThat(service.waitingFor("B")).containsExactly("ORD-BO");

    service.recordNotification("ORD-BO", "ORDER_CANCELLED", null); // cancelled while waiting
    assertThat(service.get("ORD-BO").isWaitingForStock()).isFalse();
    assertThat(service.get("ORD-BO").getBackorderUntil()).isEqualTo(first);
    assertThat(service.waitingFor("B")).isEmpty();
  }

  // ---------- Fraud checks ----------

  @Test
  void fraudChecksAreKeptPerCheckAndARetryReplacesTheResult() {
    service.register("ORD-FR", null, "api", "ana@example.com", "STANDARD", 50.0);
    service.recordFraudCheck("ORD-FR", new FraudCheck("EMAIL", true, false, "Disposable e-mail address (x|y)"));
    service.recordFraudCheck("ORD-FR", new FraudCheck("VELOCITY", false, false, "0 other orders"));
    service.recordFraudCheck("ORD-FR", new FraudCheck("EMAIL", true, true, "Blocked e-mail domain z")); // retried job

    assertThat(service.get("ORD-FR").getFraudChecks()).containsExactly(
        new FraudCheck("VELOCITY", false, false, "0 other orders"),
        new FraudCheck("EMAIL", true, true, "Blocked e-mail domain z"));
    service.recordFraudCheck("ORD-NOPE", new FraudCheck("EMAIL", false, false, "fine")); // skipped, no error
  }

  @Test
  void blockedOrderEndsAsRejected() {
    service.register("ORD-FB", null, "api", "sam@blocked.test", "STANDARD", 50.0);
    service.recordNotification("ORD-FB", "ORDER_BLOCKED", null);
    assertThat(service.get("ORD-FB").getStatus()).isEqualTo(OrderStatus.REJECTED);
  }

  // ---------- Approval deadlines ----------

  @Test
  void approvalDeadlineRemindersAndHandOverAreRecorded() {
    service.register("ORD-AP", null, "api", "ana@example.com", "STANDARD", 5000.0);
    assertThat(service.get("ORD-AP").getApprovalDueAt()).isNull();
    assertThat(service.get("ORD-AP").getApprovalReminders()).isZero();

    service.recordApprovalOpened("ORD-AP", java.time.Instant.parse("2026-12-08T10:05:00.123Z"), "approvers", 1);
    assertThat(service.get("ORD-AP").getApprovalDueAt()).isEqualTo(java.time.Instant.parse("2026-12-08T10:05:00Z"));
    assertThat(service.get("ORD-AP").getApprovalGroup()).isEqualTo("approvers");

    assertThat(service.recordApprovalReminder("ORD-AP")).isEqualTo("approvers");
    service.recordApprovalEscalated("ORD-AP", "managers");
    assertThat(service.recordApprovalReminder("ORD-AP")).isEqualTo("managers"); // reminders follow the hand-over

    OrderEntity order = service.get("ORD-AP");
    assertThat(order.getApprovalReminders()).isEqualTo(2);
    assertThat(order.getApprovalGroup()).isEqualTo("managers");
    assertThat(order.getApprovalEscalatedAt()).isNotNull();
    assertThat(order.getStatus()).isEqualTo(OrderStatus.RECEIVED); // deadlines don't change the status

    assertThat(service.recordApprovalReminder("ORD-NOPE")).isNull(); // unknown orders are skipped
  }

  @Test
  void fourEyesRuleNeedsADifferentPersonForTheSecondRound() {
    service.register("ORD-4E", null, "api", "ana@example.com", "STANDARD", 12000.0);
    java.time.Instant first = service.recordApprovalOpened("ORD-4E", java.time.Instant.parse("2026-12-08T10:05:00Z"), "approvers", 2);
    service.recordApprovalEscalated("ORD-4E", "managers");
    java.time.Instant second = service.recordApprovalOpened("ORD-4E", java.time.Instant.parse("2026-12-08T10:09:00Z"), "approvers", 2);
    assertThat(second).isEqualTo(first);                                      // round 2 keeps the deadline...
    assertThat(service.get("ORD-4E").getApprovalGroup()).isEqualTo("managers"); // ...and the hand-over
    assertThat(service.get("ORD-4E").getApprovalsNeeded()).isEqualTo(2);

    assertThat(service.claimApprovalRound("ORD-4E", 1, "Anna")).isNull();
    assertThat(service.claimApprovalRound("ORD-4E", 1, "Anna")).isNull();     // retried listener job: fine
    assertThat(service.claimApprovalRound("ORD-4E", 2, "anna"))               // any case
        .isEqualTo("Anna already decided round 1 of this order; a second person must decide round 2 (four-eyes rule)");
    assertThat(service.claimApprovalRound("ORD-4E", 2, "Bob")).isNull();
    assertThat(service.get("ORD-4E").getApprovalDecidedBy()).containsExactly(
        java.util.Map.entry(1, "Anna"), java.util.Map.entry(2, "Bob"));
    assertThat(service.claimApprovalRound("ORD-NOPE", 1, "Anna")).isNull(); // unknown order: no rule to apply
  }

  @Test
  void addressCanChangeUntilTheParcelIsWithTheCarrier() {
    service.register("ORD-AD", null, "api", "ana@example.com", "STANDARD", 50.0);
    service.recordShippingAddress("ORD-AD", "  Old Street 1\n 10115   Berlin ");
    assertThat(service.get("ORD-AD").getShippingAddress()).isEqualTo("Old Street 1, 10115 Berlin");

    OrderService.AddressChange first = service.changeAddress("ORD-AD", "New Road 5, Hamburg");
    assertThat(first.applied()).isTrue();
    assertThat(first.address()).isEqualTo("New Road 5, Hamburg");
    service.recordShippingAddress("ORD-AD", "Old Street 1, 10115 Berlin"); // retried register job: no undo
    assertThat(service.get("ORD-AD").getShippingAddress()).isEqualTo("New Road 5, Hamburg");
    assertThat(service.changeAddress("ORD-AD", "New Road 5, Hamburg").applied()).isTrue(); // same again
    assertThat(service.get("ORD-AD").getAddressChanges()).isEqualTo(1);
    assertThat(service.changeAddress("ORD-AD", "   ").reason()).isEqualTo("No address given");

    service.recordShipment("ORD-AD", "TRK-1");
    assertThat(service.get("ORD-AD").getShippedTo()).isEqualTo("New Road 5, Hamburg");
    OrderService.AddressChange late = service.changeAddress("ORD-AD", "Too Late 1");
    assertThat(late.applied()).isFalse();
    assertThat(late.address()).isEqualTo("New Road 5, Hamburg");
    assertThat(late.reason()).isEqualTo("The parcel is already with the carrier (tracking TRK-1)");
    assertThat(service.get("ORD-AD").getAddressChangeNote()).startsWith("Refused: The parcel is already");
    assertThat(OrderService.addressChangeRefusal(service.get("ORD-AD"))).contains("TRK-1");
    assertThat(service.changeAddress("ORD-NOPE", "Anywhere").applied()).isFalse();
  }

  @Test
  void addressNotificationsDoNotChangeTheStatus() {
    assertThat(OrderStatus.fromNotificationTemplate("ADDRESS_CHANGED")).isNull();
    assertThat(OrderStatus.fromNotificationTemplate("ADDRESS_CHANGE_REFUSED")).isNull();
  }

  @Test
  void backorderNotificationDoesNotChangeTheStatus() {
    service.register("ORD-BO2", null, "api", "ana@example.com", "STANDARD", 10.0);
    service.recordNotification("ORD-BO2", "ORDER_BACKORDERED", null);
    assertThat(service.get("ORD-BO2").getStatus()).isEqualTo(OrderStatus.RECEIVED);
  }
}
