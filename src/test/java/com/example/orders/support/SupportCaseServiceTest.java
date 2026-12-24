package com.example.orders.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.config.AppProperties;
import com.example.orders.giftcards.GiftCardService;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnService;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** Support case rules and the idempotent steps of its ad-hoc sub-process, against an in-memory H2 database. */
@DataJpaTest
@Import({SupportCaseService.class, OrderService.class, GiftCardService.class, ReturnService.class,
    InventoryService.class, SupportCaseServiceTest.Config.class})
class SupportCaseServiceTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      return new AppProperties(null, null, null, null,
          new AppProperties.Returns(Duration.ofDays(14), Duration.ofDays(14)), null, null, null, null);
    }
  }

  @Autowired private SupportCaseService support;
  @Autowired private OrderService orders;
  @Autowired private GiftCardService giftCards;
  @Autowired private ReturnService returns;
  @Autowired private InventoryService inventory;

  @BeforeEach
  void orders() {
    inventory.save("MOUSE", "Mouse", 10, 0, 20);
    orders.register("ORD-NEW", 1L, "api", "new@example.com", "STANDARD", 80.0); // not paid yet
    orders.register("ORD-PAID", 2L, "api", "paid@example.com", "STANDARD", 100.0);
    orders.recordPayment("ORD-PAID", "TX-1");
    orders.register("ORD-SENT", 3L, "api", "sent@example.com", "STANDARD", 120.0);
    orders.recordPayment("ORD-SENT", "TX-2");
    orders.recordShipment("ORD-SENT", "TRK-1");
  }

  private String open(String orderId, String topic) {
    String caseId = support.open(orderId, topic, "Something went wrong").getCaseId();
    support.attachProcess(caseId, 99L);
    return caseId;
  }

  @Test
  void anOrderHasOneOpenCaseAtATime() {
    String first = open("ORD-PAID", "BILLING");
    assertThat(first).startsWith("CASE-");
    assertThat(support.get(first).getStatus()).isEqualTo(SupportCaseEntity.OPEN);
    assertThat(support.get(first).getCustomerEmail()).isEqualTo("paid@example.com");

    assertThatThrownBy(() -> support.open("ORD-PAID", "OTHER", "Again"))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining(first);
    assertThatThrownBy(() -> support.open("NOPE", "OTHER", "x")).isInstanceOf(OrderNotFoundException.class);

    support.close(support.request(first, SupportCaseService.CLOSE, null, "Explained the invoice").getActionId());
    assertThat(open("ORD-PAID", "OTHER")).isNotEqualTo(first); // a closed case doesn't block a new one
  }

  @Test
  void aLateDeliveryStartsWithACallBack() {
    assertThat(SupportCaseService.initialSteps("LATE_DELIVERY")).containsExactly(SupportCaseService.CALLBACK);
    assertThat(SupportCaseService.initialSteps("DAMAGED_ITEM")).isEmpty();

    String caseId = open("ORD-SENT", "LATE_DELIVERY");
    assertThat(support.actions(caseId)).singleElement()
        .satisfies(a -> {
          assertThat(a.getKind()).isEqualTo(SupportCaseService.CALLBACK);
          assertThat(a.getStatus()).isEqualTo(SupportActionEntity.REQUESTED);
        });
    assertThat(support.limits(caseId).callOpen()).isTrue();
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.CALLBACK, null, null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("already waiting");

    SupportActionEntity call = support.requireOpenCall(caseId);
    support.recordCall(call.getActionId(), "Parcel is with the neighbour");
    support.recordCall(call.getActionId(), "late duplicate"); // no second write
    assertThat(support.actions(caseId).get(0).getResult()).isEqualTo("Parcel is with the neighbour");
    assertThat(support.limits(caseId).callOpen()).isFalse();
    assertThatThrownBy(() -> support.requireOpenCall(caseId)).isInstanceOf(SupportConflictException.class);
  }

  // ---------- Cases Claude handles ----------

  private String openForClaude(String orderId, String topic) {
    String caseId = support.open(orderId, topic, "Something went wrong", SupportCaseEntity.CLAUDE).getCaseId();
    support.attachProcess(caseId, 98L);
    return caseId;
  }

  @Test
  void claudeStartsWithNoStepsEvenForALateDelivery() {
    String caseId = openForClaude("ORD-SENT", "LATE_DELIVERY");
    assertThat(support.get(caseId).getHandler()).isEqualTo(SupportCaseEntity.CLAUDE);
    assertThat(support.get(caseId).isHandledByClaude()).isTrue();
    assertThat(support.actions(caseId)).isEmpty(); // Claude decides whether to call
    assertThat(support.get(open("ORD-PAID", "OTHER")).getHandler()).isEqualTo(SupportCaseEntity.PERSON);
  }

  @Test
  void aStepClaudeAsksForIsRecordedOnceEvenIfTheJobComesAgain() {
    String caseId = openForClaude("ORD-PAID", "BILLING");
    SupportActionEntity first = support.requestOnce(caseId, "ACT-AI-1", SupportCaseService.REFUND, new BigDecimal("30"), "Charged twice");
    SupportActionEntity again = support.requestOnce(caseId, "ACT-AI-1", SupportCaseService.REFUND, new BigDecimal("30"), "Charged twice");
    assertThat(again.getActionId()).isEqualTo(first.getActionId());
    assertThat(support.actions(caseId)).hasSize(1);
    assertThat(support.limits(caseId).refundable()).isEqualByComparingTo("70.00"); // counted once
    // The rules are the same as for a person
    assertThatThrownBy(() -> support.requestOnce(caseId, "ACT-AI-2", SupportCaseService.GIFT_CARD, new BigDecimal("80"), null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("at most 50.00");
  }

  @Test
  void theLookUpToolShowsWhatClaudeMayStillDo() {
    String caseId = openForClaude("ORD-SENT", "DAMAGED_ITEM");
    support.refund(support.requestOnce(caseId, "ACT-AI-3", SupportCaseService.REFUND, new BigDecimal("20"), "Scratch").getActionId());

    var facts = support.facts(caseId);
    assertThat(facts).containsEntry("orderId", "ORD-SENT").containsEntry("orderStatus", "SHIPPED")
        .containsEntry("paid", true).containsEntry("shipped", true).containsEntry("replacementPossible", true)
        .containsEntry("callBackWaiting", false).containsEntry("customerSaid", "Something went wrong");
    assertThat((BigDecimal) facts.get("refundableEur")).isEqualByComparingTo("100.00");
    assertThat((BigDecimal) facts.get("goodwillLeftEur")).isEqualByComparingTo("50.00");
    assertThat((List<?>) facts.get("stepsSoFar")).singleElement()
        .satisfies(s -> assertThat(s).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("step", "REFUND")
            .containsEntry("status", SupportActionEntity.DONE).containsEntry("why", "Scratch"));
  }

  @Test
  void aCallClaudeAsksForIsRecordedOnce() {
    String caseId = openForClaude("ORD-SENT", "LATE_DELIVERY");
    support.recordClaudeCall(caseId, "ACT-AI-4", "Is the parcel with a neighbour?");
    support.recordClaudeCall(caseId, "ACT-AI-5", "Asked again while one waits");
    assertThat(support.actions(caseId)).singleElement().satisfies(a -> {
      assertThat(a.getKind()).isEqualTo(SupportCaseService.CALLBACK);
      assertThat(a.getNote()).isEqualTo("Is the parcel with a neighbour?");
    });
    SupportActionEntity call = support.requireOpenCall(caseId); // "Log call" works as for a person
    assertThat(call.getActionId()).isEqualTo("ACT-AI-4");
  }

  @Test
  void claudesAnswerClosesTheCase() {
    String caseId = openForClaude("ORD-SENT", "LATE_DELIVERY");
    support.recordClaudeCall(caseId, "ACT-AI-6", "When is the customer home?");

    SupportCaseEntity closed = support.closeByClaude(caseId, "  We sent you a 10 EUR gift card for the delay.  ");
    assertThat(closed.getStatus()).isEqualTo(SupportCaseEntity.CLOSED);
    assertThat(closed.getResolution()).isEqualTo("We sent you a 10 EUR gift card for the delay.");
    assertThat(support.actions(caseId)).extracting(SupportActionEntity::getKind, SupportActionEntity::getStatus)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(SupportCaseService.CALLBACK, SupportActionEntity.CANCELLED),
            org.assertj.core.groups.Tuple.tuple(SupportCaseService.CLOSE, SupportActionEntity.DONE));
    // a retried job changes nothing
    assertThat(support.closeByClaude(caseId, "Other text").getResolution()).isEqualTo(closed.getResolution());
    assertThat(support.actions(caseId)).hasSize(2);
  }

  @Test
  void aCaseClaudeCouldNotHandleGoesToAPerson() {
    String caseId = openForClaude("ORD-PAID", "OTHER");
    support.recordClaudeCall(caseId, "ACT-AI-7", "What happened?");

    assertThat(support.handOver(caseId, 555L)).isTrue();
    SupportCaseEntity c = support.get(caseId);
    assertThat(c.getHandler()).isEqualTo(SupportCaseEntity.PERSON);
    assertThat(c.getProcessInstanceKey()).isEqualTo(555L);
    assertThat(c.getStatus()).isEqualTo(SupportCaseEntity.OPEN);
    assertThat(support.actions(caseId)).singleElement()
        .satisfies(a -> assertThat(a.getStatus()).isEqualTo(SupportActionEntity.CANCELLED));
    assertThat(support.handOver(caseId, 556L)).isFalse(); // handed over already
    assertThat(support.get(caseId).getProcessInstanceKey()).isEqualTo(555L);
  }

  @Test
  void refundsAddUpToAtMostWhatWasPaid() {
    String caseId = open("ORD-PAID", "DAMAGED_ITEM");
    assertThat(support.limits(caseId).refundable()).isEqualByComparingTo("100.00");

    SupportActionEntity first = support.request(caseId, SupportCaseService.REFUND, new BigDecimal("60"), null);
    // Started but not run yet: it already counts, so a second request can't overshoot
    assertThat(support.limits(caseId).refundable()).isEqualByComparingTo("40.00");
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.REFUND, new BigDecimal("50"), null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("At most 40.00 EUR");

    SupportActionEntity done = support.refund(first.getActionId());
    assertThat(done.getStatus()).isEqualTo(SupportActionEntity.DONE);
    assertThat(done.getResult()).startsWith("RF-");
    assertThat(support.refund(first.getActionId()).getResult()).isEqualTo(done.getResult()); // retried job

    support.request(caseId, SupportCaseService.REFUND, new BigDecimal("40"), null);
    assertThat(support.limits(caseId).refundable()).isEqualByComparingTo("0.00");
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.REFUND, new BigDecimal("0.01"), null))
        .isInstanceOf(SupportConflictException.class);
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.REFUND, null, null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("needs an amount");
  }

  @Test
  void nothingIsRefundedOnAnOrderThatWasNotPaid() {
    String caseId = open("ORD-NEW", "BILLING");
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.REFUND, BigDecimal.TEN, null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("hasn't paid");
  }

  @Test
  void theWorkerChecksAgainWhenTheStepRuns() {
    // Two refunds of 70 can't both be requested, but the refund the worker runs is re-checked
    // against what was really refunded: here a return refunded the order in the meantime.
    orders.recordNotification("ORD-SENT", "ORDER_COMPLETED", null);
    String caseId = open("ORD-SENT", "DAMAGED_ITEM");
    SupportActionEntity refund = support.request(caseId, SupportCaseService.REFUND, new BigDecimal("70"), null);

    String returnId = returns.open("ORD-SENT", "DAMAGED", null).getReturnId();
    assertThat(returns.refund(returnId).amount()).isEqualByComparingTo("120.00");
    returns.recordNotification(returnId, "RETURN_REFUNDED", "DAMAGED", null);

    SupportActionEntity result = support.refund(refund.getActionId());
    assertThat(result.getStatus()).isEqualTo(SupportActionEntity.REFUSED);
    assertThat(result.getResult()).contains("0.00");
  }

  @Test
  void aReturnRefundsOnlyWhatSupportHasNotRefundedYet() {
    orders.recordNotification("ORD-SENT", "ORDER_COMPLETED", null);
    String caseId = open("ORD-SENT", "DAMAGED_ITEM");
    support.refund(support.request(caseId, SupportCaseService.REFUND, new BigDecimal("20"), null).getActionId());

    String returnId = returns.open("ORD-SENT", "DAMAGED", null).getReturnId();
    assertThat(returns.refund(returnId).amount()).isEqualByComparingTo("100.00"); // 120 paid - 20 by support
  }

  @Test
  void goodwillGiftCardsAreCappedPerCase() {
    String caseId = open("ORD-PAID", "OTHER");
    SupportActionEntity card = support.request(caseId, SupportCaseService.GIFT_CARD, new BigDecimal("30"), null);
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.GIFT_CARD, new BigDecimal("25"), null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("20.00 EUR is left");

    SupportActionEntity done = support.sendGiftCard(card.getActionId());
    assertThat(done.getStatus()).isEqualTo(SupportActionEntity.DONE);
    assertThat(support.sendGiftCard(card.getActionId()).getResult()).isEqualTo(done.getResult()); // one card only
    assertThat(giftCards.giftCard(done.getResult()).balance()).isEqualByComparingTo("30.00");
    assertThat(giftCards.giftCard(done.getResult()).recipientEmail()).isEqualTo("paid@example.com");
    assertThat(support.limits(caseId).giftCardLeft()).isEqualByComparingTo("20.00");
  }

  @Test
  void aReplacementNeedsAShippedOrder() {
    String notSent = open("ORD-PAID", "WRONG_ITEM");
    assertThat(support.limits(notSent).canReplace()).isFalse();
    assertThatThrownBy(() -> support.request(notSent, SupportCaseService.REPLACEMENT, null, null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("hasn't shipped");

    String sent = open("ORD-SENT", "WRONG_ITEM");
    SupportActionEntity replacement = support.sendReplacement(
        support.request(sent, SupportCaseService.REPLACEMENT, null, "Blue, not red").getActionId());
    assertThat(replacement.getStatus()).isEqualTo(SupportActionEntity.DONE);
    assertThat(replacement.getResult()).startsWith("RS-");
    assertThat(replacement.getNote()).isEqualTo("Blue, not red");
  }

  @Test
  void closingCancelsWhatIsStillWaitingAndStopsNewSteps() {
    String caseId = open("ORD-SENT", "LATE_DELIVERY"); // a call back is waiting
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.CLOSE, null, " "))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("how the case was resolved");

    SupportActionEntity close = support.request(caseId, SupportCaseService.CLOSE, null, "Parcel arrived today");
    assertThat(support.get(caseId).getStatus()).isEqualTo(SupportCaseEntity.CLOSING);
    assertThatThrownBy(() -> support.request(caseId, SupportCaseService.GIFT_CARD, BigDecimal.ONE, null))
        .isInstanceOf(SupportConflictException.class)
        .hasMessageContaining("CLOSING");

    SupportCaseEntity closed = support.close(close.getActionId());
    support.close(close.getActionId()); // retried job
    assertThat(closed.getStatus()).isEqualTo(SupportCaseEntity.CLOSED);
    assertThat(closed.getResolution()).isEqualTo("Parcel arrived today");
    assertThat(closed.getClosedAt()).isNotNull();
    List<SupportActionEntity> steps = support.actions(caseId);
    assertThat(steps).extracting(SupportActionEntity::getKind, SupportActionEntity::getStatus).containsExactly(
        org.assertj.core.groups.Tuple.tuple(SupportCaseService.CALLBACK, SupportActionEntity.CANCELLED),
        org.assertj.core.groups.Tuple.tuple(SupportCaseService.CLOSE, SupportActionEntity.DONE));
  }

  @Test
  void aStepThatCouldNotBeStartedInCamundaIsAbandoned() {
    String caseId = open("ORD-PAID", "OTHER");
    SupportActionEntity close = support.request(caseId, SupportCaseService.CLOSE, null, "Done");
    support.abandon(close.getActionId(), "Not started: Camunda unreachable");
    assertThat(support.get(caseId).getStatus()).isEqualTo(SupportCaseEntity.OPEN); // can be closed again
    assertThat(support.actions(caseId).get(0).getStatus()).isEqualTo(SupportActionEntity.CANCELLED);
  }

  @Test
  void refundableIsWhatWasPaidLessEarlierRefunds() {
    assertThat(SupportCaseService.refundable(true, new BigDecimal("100"), new BigDecimal("0"), new BigDecimal("30")))
        .isEqualByComparingTo("70.00");
    assertThat(SupportCaseService.refundable(true, new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO))
        .isEqualByComparingTo("0.00");
    assertThat(SupportCaseService.refundable(true, new BigDecimal("100"), new BigDecimal("90"), new BigDecimal("30")))
        .isEqualByComparingTo("0.00"); // never negative
    assertThat(SupportCaseService.refundable(false, new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO))
        .isEqualByComparingTo("0.00");
  }
}
