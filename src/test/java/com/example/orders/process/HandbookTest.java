package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.Handbook.Guide;
import com.example.orders.process.Handbook.Step;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HandbookTest {

  private static Guide guide(String processId) throws IOException {
    try (InputStream in = HandbookTest.class.getResourceAsStream("/camunda/" + processId + ".bpmn")) {
      return Handbook.of(processId, null, 3, new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static Step step(List<Step> steps, String id) {
    return steps.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
  }

  @Test
  void stepsComeInTheOrderOfTheFlow() throws IOException {
    List<String> ids = guide("order-process").steps().stream().map(Step::id).toList();
    assertThat(ids).startsWith("StartEvent_OrderReceived", "Task_RegisterOrder").doesNotHaveDuplicates()
        .containsSubsequence("Task_ReserveStock", "UserTask_ApproveOrder", "Task_ChargeCard", "CallActivity_ShipAndDeliver", "End_Completed")
        .as("undo steps are told with the step they undo, nameless joins not at all")
        .doesNotContain("Task_RefundPayment", "Gateway_JoinPaid", "Boundary_CardDeclined");
    assertThat(ids.get(ids.size() - 1)).startsWith("EventSubProcess");
  }

  @Test
  void aStepSaysWhoDoesItAndWhatCanHappen() throws IOException {
    List<Step> steps = guide("order-process").steps();
    Step charge = step(steps, "Task_ChargeCard");
    assertThat(charge.text()).contains("job `charge-card`", "up to 3 attempts");
    assertThat(charge.events()).anyMatch(e -> e.contains("`CARD_DECLINED`")).anyMatch(e -> e.contains("Undone by \"Refund payment\""));
    assertThat(step(steps, "UserTask_ApproveOrder").documentation()).contains("Four-eyes rule");
    assertThat(step(steps, "Gateway_CardNeeded").ways()).anyMatch(w -> w.contains("`cardAmount > 0`")).anyMatch(w -> w.endsWith("(otherwise)"));
    assertThat(step(steps, "Task_ResumeBackorder").ways()).as("back to an earlier step").containsExactly("Goes on with: Reserve stock (per item)");
    assertThat(step(step(steps, "SubProcess_FraudChecks").steps(), "End_Blocklisted").text()).contains("stops everything else");
  }

  @ParameterizedTest
  @ValueSource(strings = {"order-process", "shipping-process", "restock-process", "return-process", "recall-process",
      "subscription-process", "stock-report", "support-case", "waitlist-process", "feedback-process",
      "scheduled-order", "webhook-delivery", "stock-count", "ops-digest"})
  void everyProcessCanBeTold(String processId) throws IOException {
    Guide g = guide(processId);
    assertThat(g.steps()).isNotEmpty();
    String text = Handbook.markdown(List.of(g));
    assertThat(text).startsWith("# " + processId).contains("version 3").doesNotContain("`?`").doesNotContain("null and waits").doesNotContain("``");
  }

  @Test
  void attributesAreFoundAlsoAfterValuesWithCommas() {
    assertThat(Handbook.part("candidateGroups =[\"a\", \"b\"], assignee x", "candidateGroups")).isEqualTo("=[\"a\", \"b\"]");
    assertThat(Handbook.part("retries 3, type charge-card", "type")).isEqualTo("charge-card");
    assertThat(Handbook.part("retries 3", "type")).isEmpty();
  }

  @Test
  void namesCannotAddMarkup() {
    assertThat(Handbook.escape("<b>a_b</b> `x_y`")).isEqualTo("\\<b\\>a\\_b\\</b\\> `x_y`");
  }
}
