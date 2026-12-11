package com.example.orders.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(Feedback.class)
class FeedbackTest {

  @Autowired private Feedback feedback;

  @Test
  void answeredOnceWhileAsked() {
    feedback.asked("ORD-1", "a@example.com", "VIP", 7L);
    assertThat(feedback.asked("ORD-1", "other@example.com", null, 8L).processInstanceKey()).as("a retried job keeps the first").isEqualTo(7L);
    var answered = feedback.answer("ORD-1", 4, "  Fast!  ");
    assertThat(answered.status()).isEqualTo("ANSWERED");
    assertThat(answered.comment()).isEqualTo("Fast!");
    assertThatThrownBy(() -> feedback.answer("ORD-1", 5, null)).hasMessageContaining("409").hasMessageContaining("rated already");
    assertThatThrownBy(() -> feedback.answer("ORD-2", 5, null)).hasMessageContaining("404");
    assertThat(feedback.noAnswer("ORD-1").status()).as("answered stays answered").isEqualTo("ANSWERED");
  }

  @Test
  void tooLateToAnswer() {
    feedback.asked("ORD-1", "a@example.com", null, 7L);
    assertThat(feedback.noAnswer("ORD-1").status()).isEqualTo("NO_ANSWER");
    assertThatThrownBy(() -> feedback.answer("ORD-1", 5, " ")).hasMessageContaining("is over");
  }

  @Test
  void theFollowUpAndWhatItMadeAreKept() {
    feedback.asked("ORD-1", "a@example.com", null, 7L);
    feedback.answer("ORD-1", 2, "");
    feedback.promoCode("ORD-1", "SORRY-1");
    var done = feedback.followedUp("ORD-1", "APOLOGY");
    assertThat(done.comment()).isNull();
    assertThat(done.promoCode()).isEqualTo("SORRY-1");
    assertThat(done.followUp()).isEqualTo("APOLOGY");
    assertThat(done.endedAt()).isNotNull();
  }

  @Test
  void summaryCountsRatingsAndTheAnswerRate() {
    for (int i = 1; i <= 6; i++) {
      feedback.asked("ORD-" + i, "a@example.com", null, (long) i);
    }
    feedback.answer("ORD-1", 5, null);
    feedback.followedUp("ORD-1", "THANK");
    feedback.answer("ORD-2", 4, null);
    feedback.answer("ORD-3", 1, "broken");
    feedback.followedUp("ORD-3", "CASE");
    feedback.noAnswer("ORD-4");
    var s = feedback.summary(30, 3);
    assertThat(s.asked()).isEqualTo(6);
    assertThat(s.waiting()).isEqualTo(2);
    assertThat(s.answered()).isEqualTo(3);
    assertThat(s.answerRate()).isEqualTo(75); // 3 of the 4 that ended
    assertThat(s.average()).isEqualTo(3.3);
    assertThat(s.ratings()).isEqualTo(List.of(1L, 0L, 0L, 1L, 1L));
    assertThat(s.followUps()).containsEntry("THANK", 1L).containsEntry("CASE", 1L).containsEntry("APOLOGY", 0L);
    assertThat(s.latest()).hasSize(3);
  }
}
