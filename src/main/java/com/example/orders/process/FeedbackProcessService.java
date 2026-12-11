package com.example.orders.process;

import com.example.orders.feedback.Feedback;
import com.example.orders.feedback.Feedback.View;
import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Starts feedback-process when an order is delivered (a message start event, not a call from
 * order-process), and passes the customer's answer to it.
 */
@Service
public class FeedbackProcessService {

  public static final String PROCESS_ID = "feedback-process";
  static final String DELIVERED = "OrderDelivered";
  static final String GIVEN = "FeedbackGiven";
  private static final Logger LOG = LoggerFactory.getLogger(FeedbackProcessService.class);

  private final CamundaClient camunda;
  private final Feedback feedback;
  private final Duration askAfter;
  private final Duration answerWithin;

  public FeedbackProcessService(CamundaClient camunda, Feedback feedback,
      @Value("${app.feedback.ask-after:PT20S}") Duration askAfter,
      @Value("${app.feedback.answer-within:P7D}") Duration answerWithin) {
    this.camunda = camunda;
    this.feedback = feedback;
    this.askAfter = askAfter;
    this.answerWithin = answerWithin;
  }

  /**
   * The order was delivered. Time to live 0: the start event always listens, and a message that is
   * kept would start a second instance once the first one ends.
   */
  public void orderDelivered(String orderId, String email, String tier) {
    try {
      Map<String, Object> variables = new HashMap<>();
      variables.put("orderId", orderId);
      variables.put("customerEmail", email);
      variables.put("customerTier", tier == null ? "STANDARD" : tier);
      variables.put("askAfter", askAfter.toString());
      variables.put("answerWithin", answerWithin.toString());
      camunda.newPublishMessageCommand().messageName(DELIVERED).correlationKey(orderId).timeToLive(Duration.ZERO)
          .variables(variables).send().join();
    } catch (RuntimeException e) {
      // The order is delivered either way; no feedback question is no reason to fail its job
      LOG.warn("[feedback] could not start feedback-process for {}: {}", orderId, e.getMessage());
    }
  }

  /** Records the answer, then hands it to the waiting instance. */
  public View answer(String orderId, int rating, String comment) {
    View answered = feedback.answer(orderId, rating, comment);
    Map<String, Object> variables = new HashMap<>();
    variables.put("rating", rating);
    variables.put("comment", answered.comment());
    // A TTL: the answer can come while "Ask for feedback" is still completing
    camunda.newPublishMessageCommand().messageName(GIVEN).correlationKey(orderId).timeToLive(Duration.ofHours(1))
        .messageId(GIVEN + ":" + orderId).variables(variables).send().join();
    return answered;
  }
}
