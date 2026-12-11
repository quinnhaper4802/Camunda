package com.example.orders.feedback;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Customer feedback on delivered orders: the data of feedback-process. */
@Service
public class Feedback {

  public static final String ASKED = "ASKED";
  public static final String ANSWERED = "ANSWERED";
  public static final String NO_ANSWER = "NO_ANSWER";

  public record View(String orderId, String customerEmail, String customerTier, String status, Instant askedAt,
      Long processInstanceKey, Integer rating, String comment, Instant answeredAt, String followUp, String promoCode,
      String caseId, Instant endedAt) {
    static View of(FeedbackEntity f) {
      return new View(f.getOrderId(), f.getCustomerEmail(), f.getCustomerTier(), f.getStatus(), f.getAskedAt(),
          f.getProcessInstanceKey(), f.getRating(), f.getComment(), f.getAnsweredAt(), f.getFollowUp(), f.getPromoCode(),
          f.getCaseId(), f.getEndedAt());
    }
  }

  /**
   * ratings: how many answers gave 1, 2, 3, 4 and 5 stars. answerRate: answered of those that
   * ended (answered or not in time), in percent; null before any ended.
   */
  public record Summary(int days, long asked, long waiting, long answered, long noAnswer, Integer answerRate,
      Double average, List<Long> ratings, Map<String, Long> followUps, List<View> latest) {}

  private final FeedbackRepository feedback;

  public Feedback(FeedbackRepository feedback) {
    this.feedback = feedback;
  }

  /** "Ask for feedback": the question is out. A retried job keeps the first record. */
  @Transactional
  public View asked(String orderId, String email, String tier, Long processInstanceKey) {
    return View.of(feedback.findById(orderId)
        .orElseGet(() -> feedback.save(new FeedbackEntity(orderId, email, tier, processInstanceKey))));
  }

  /** The customer's answer: only once, and only while the order waits for it. */
  @Transactional
  public View answer(String orderId, int rating, String comment) {
    FeedbackEntity f = feedback.findForUpdate(orderId).orElseThrow(() -> notFound(orderId));
    if (!ASKED.equals(f.getStatus())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, ANSWERED.equals(f.getStatus())
          ? "Order " + orderId + " was rated already." : "The time to answer for order " + orderId + " is over.");
    }
    f.answer(rating, comment == null || comment.isBlank() ? null : comment.strip());
    return View.of(f);
  }

  @Transactional
  public View noAnswer(String orderId) {
    FeedbackEntity f = find(orderId);
    if (ASKED.equals(f.getStatus())) {
      f.noAnswer();
    }
    return View.of(f);
  }

  @Transactional
  public void promoCode(String orderId, String code) {
    find(orderId).promoCode(code);
  }

  @Transactional
  public void caseId(String orderId, String caseId) {
    find(orderId).caseId(caseId);
  }

  /** The follow-up was sent: the feedback is done. */
  @Transactional
  public View followedUp(String orderId, String followUp) {
    FeedbackEntity f = find(orderId);
    f.followedUp(followUp, null, null);
    return View.of(f);
  }

  @Transactional(readOnly = true)
  public View get(String orderId) {
    return View.of(find(orderId));
  }

  @Transactional(readOnly = true)
  public Summary summary(int days, int limit) {
    Instant since = Instant.now().minus(Duration.ofDays(days));
    List<FeedbackEntity> all = feedback.findByAskedAtAfter(since);
    long answered = all.stream().filter(f -> ANSWERED.equals(f.getStatus())).count();
    long noAnswer = all.stream().filter(f -> NO_ANSWER.equals(f.getStatus())).count();
    Long[] ratings = {0L, 0L, 0L, 0L, 0L};
    all.stream().map(FeedbackEntity::getRating).filter(Objects::nonNull).forEach(r -> ratings[r - 1]++);
    Map<String, Long> followUps = new LinkedHashMap<>();
    for (String kind : List.of("THANK", "APOLOGY", "CASE")) {
      followUps.put(kind, all.stream().filter(f -> kind.equals(f.getFollowUp())).count());
    }
    var avg = all.stream().map(FeedbackEntity::getRating).filter(Objects::nonNull).mapToInt(Integer::intValue).average();
    return new Summary(days, all.size(), all.size() - answered - noAnswer, answered, noAnswer,
        answered + noAnswer == 0 ? null : (int) Math.round(100.0 * answered / (answered + noAnswer)),
        avg.isPresent() ? Math.round(avg.getAsDouble() * 10) / 10.0 : null, List.of(ratings), followUps,
        feedback.findByAskedAtAfterOrderByAskedAtDesc(since, PageRequest.of(0, limit)).stream().map(View::of).toList());
  }

  private FeedbackEntity find(String orderId) {
    return feedback.findById(orderId).orElseThrow(() -> notFound(orderId));
  }

  private static ResponseStatusException notFound(String orderId) {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Order " + orderId + " wasn't asked for feedback (yet).");
  }
}
