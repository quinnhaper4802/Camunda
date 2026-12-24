package com.example.orders.workers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.config.AppProperties;
import com.example.orders.giftcards.GiftCardService;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderService;
import com.example.orders.process.SupportProcessService;
import com.example.orders.returns.ReturnService;
import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import io.camunda.client.api.response.ActivatedJob;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Claude's tools in support-case-ai: what they do and what they answer Claude. */
@DataJpaTest
@Import({SupportAgentWorker.class, SupportCaseService.class, OrderService.class, GiftCardService.class,
    ReturnService.class, InventoryService.class, SupportAgentWorkerTest.Config.class})
class SupportAgentWorkerTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      return new AppProperties(null, null, null, null,
          new AppProperties.Returns(Duration.ofDays(14), Duration.ofDays(14)), null, null, null, null);
    }
  }

  @Autowired private SupportAgentWorker worker;
  @Autowired private SupportCaseService support;
  @Autowired private OrderService orders;
  @Autowired private InventoryService inventory;
  @MockitoBean private SupportProcessService process;

  private String caseId;

  @BeforeEach
  void aCaseForClaude() {
    inventory.save("MOUSE", "Mouse", 10, 0, 20);
    orders.register("ORD-PAID", 2L, "api", "paid@example.com", "STANDARD", 100.0);
    orders.recordPayment("ORD-PAID", "TX-1");
    caseId = support.open("ORD-PAID", "DAMAGED_ITEM", "Arrived broken", SupportCaseEntity.CLAUDE).getCaseId();
    support.attachProcess(caseId, 98L);
  }

  private static ActivatedJob job(long key) {
    ActivatedJob job = mock(ActivatedJob.class);
    when(job.getKey()).thenReturn(key);
    return job;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> answer(Map<String, Object> variables) {
    assertThat(variables).containsOnlyKeys(SupportAgentWorker.RESULT);
    return (Map<String, Object>) variables.get(SupportAgentWorker.RESULT);
  }

  @Test
  void theLookUpAnswersWithTheCaseFacts() {
    assertThat(answer(worker.lookUp(caseId))).containsEntry("orderId", "ORD-PAID").containsEntry("paid", true)
        .containsEntry("replacementPossible", false);
  }

  @Test
  void aRefundRunsAndClaudeGetsTheReference() {
    Map<String, Object> answer = answer(worker.refund(job(1), caseId, new BigDecimal("25"), "Box was dented"));
    assertThat(answer).containsEntry("step", "REFUND").containsEntry("status", SupportActionEntity.DONE);
    assertThat((String) answer.get("reference")).startsWith("RF-");

    // Camunda hands the same job out again: no second refund
    Map<String, Object> again = answer(worker.refund(job(1), caseId, new BigDecimal("25"), "Box was dented"));
    assertThat(again.get("reference")).isEqualTo(answer.get("reference"));
    assertThat(support.actions(caseId)).singleElement().satisfies(a -> {
      assertThat(a.getActionId()).isEqualTo("ACT-AI-1");
      assertThat(a.getNote()).isEqualTo("Box was dented");
    });
    assertThat(support.limits(caseId).refundable()).isEqualByComparingTo("75.00");
  }

  @Test
  void aStepTheRulesRefuseGoesBackToClaudeWithTheReason() {
    Map<String, Object> tooMuch = answer(worker.sendGiftCard(job(2), caseId, new BigDecimal("80"), "Sorry"));
    assertThat(tooMuch).containsEntry("status", SupportActionEntity.REFUSED);
    assertThat((String) tooMuch.get("reason")).contains("at most 50.00");

    Map<String, Object> notShipped = answer(worker.sendReplacement(job(3), caseId, "Same item"));
    assertThat(notShipped).containsEntry("status", SupportActionEntity.REFUSED);
    assertThat((String) notShipped.get("reason")).contains("hasn't shipped");

    Map<String, Object> noAmount = answer(worker.refund(job(4), caseId, null, "?"));
    assertThat(noAmount).containsEntry("status", SupportActionEntity.REFUSED);
    assertThat(support.actions(caseId)).isEmpty(); // nothing recorded for refused steps

    Map<String, Object> giftCard = answer(worker.sendGiftCard(job(5), caseId, new BigDecimal("15"), "Sorry"));
    assertThat(giftCard).containsEntry("status", SupportActionEntity.DONE);
  }

  @Test
  void claudesAnswerBecomesTheResolution() {
    worker.callBack(job(6), caseId, "Ask if the item works at all");
    assertThat(support.limits(caseId).callOpen()).isTrue();

    assertThat(worker.resolve(caseId, "We refunded 25 EUR for the dented box."))
        .containsEntry("resolution", "We refunded 25 EUR for the dented box.");
    assertThat(support.get(caseId).getStatus()).isEqualTo(SupportCaseEntity.CLOSED);
    assertThat(support.limits(caseId).callOpen()).isFalse(); // the waiting call was cancelled
  }

  @Test
  void whenClaudeCantRunAPersonGetsTheCase() {
    when(process.startAfterHandOver(any())).thenReturn(555L);
    worker.handOver(caseId);
    verify(process).startAfterHandOver(any());
    assertThat(support.get(caseId).getHandler()).isEqualTo(SupportCaseEntity.PERSON);
    assertThat(support.get(caseId).getProcessInstanceKey()).isEqualTo(555L);

    org.mockito.Mockito.clearInvocations(process);
    worker.handOver(caseId); // the job again: no second process
    verify(process, never()).startAfterHandOver(any());
  }
}
