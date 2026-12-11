package com.example.orders.workers;

import com.example.orders.feedback.Feedback;
import com.example.orders.feedback.Feedback.View;
import com.example.orders.notifications.Outbox;
import com.example.orders.process.SupportProcessService;
import com.example.orders.promotions.PromotionService;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import com.example.orders.support.SupportConflictException;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The jobs of feedback-process. */
@Component
public class FeedbackWorker {

  private final Feedback feedback;
  private final Outbox outbox;
  private final PromotionService promotions;
  private final SupportCaseService support;
  private final SupportProcessService supportProcess;

  public FeedbackWorker(Feedback feedback, Outbox outbox, PromotionService promotions, SupportCaseService support,
      SupportProcessService supportProcess) {
    this.feedback = feedback;
    this.outbox = outbox;
    this.promotions = promotions;
    this.support = support;
    this.supportProcess = supportProcess;
  }

  @JobWorker(type = "feedback-ask")
  public void ask(ActivatedJob job, @Variable String orderId, @Variable String customerEmail,
      @Variable(optional = true) String customerTier) {
    View f = feedback.asked(orderId, customerEmail, customerTier, job.getProcessInstanceKey());
    outbox.send(job, "FEEDBACK", orderId, f.customerEmail(), "FEEDBACK_REQUEST",
        "How was order %s? Rate it from 1 to 5 stars, and tell us what we could do better.".formatted(orderId));
  }

  /** A single-use 10% code named after the order, so a retried job saves the same code again. */
  @JobWorker(type = "feedback-apology-code")
  public Map<String, Object> apologyCode(@Variable String orderId) {
    String code = "SORRY-" + orderId.replaceFirst("^ORD-", "");
    promotions.save(code, "Apology for order " + orderId, PromotionService.PERCENT, BigDecimal.TEN, null,
        Instant.now().plus(Duration.ofDays(60)), 1, true);
    feedback.promoCode(orderId, code);
    return Map.of("promoCode", code);
  }

  /** Opens a support case, or takes the case the order already has open (also after a retry). */
  @JobWorker(type = "feedback-open-case")
  public Map<String, Object> openCase(@Variable String orderId, @Variable Integer rating,
      @Variable(optional = true) String comment) {
    View f = feedback.get(orderId);
    if (f.caseId() != null) {
      return Map.of("caseId", f.caseId());
    }
    String caseId;
    try {
      SupportCaseEntity c = support.open(orderId, "OTHER",
          "Rated the order %d of 5%s".formatted(rating, comment == null ? "." : ": " + comment));
      support.attachProcess(c.getCaseId(), supportProcess.start(c, SupportCaseService.initialSteps(c.getTopic())));
      caseId = c.getCaseId();
    } catch (SupportConflictException e) {
      caseId = support.openCaseOf(orderId).orElseThrow(() -> e);
    }
    feedback.caseId(orderId, caseId);
    return Map.of("caseId", caseId);
  }

  /** The "Notify customer: ..." and "Record: ..." tasks, told apart by the "template" header. */
  @JobWorker(type = "feedback-notify")
  public void notify(ActivatedJob job, @Variable String orderId, @CustomHeaders Map<String, String> headers,
      @Variable(optional = true) String followUp, @Variable(optional = true) String promoCode,
      @Variable(optional = true) String caseId) {
    String template = headers.getOrDefault("template", "GENERIC");
    if ("FEEDBACK_NO_ANSWER".equals(template)) {
      feedback.noAnswer(orderId);
      return;
    }
    View f = feedback.followedUp(orderId, followUp);
    String text = switch (template) {
      case "FEEDBACK_THANKS" -> "Thank you for rating order %s.".formatted(orderId);
      case "FEEDBACK_APOLOGY" -> "We're sorry order %s wasn't what you hoped for. Code %s takes 10%% off your next order."
          .formatted(orderId, promoCode);
      case "FEEDBACK_CASE" -> "We're sorry about order %s. We opened case %s and will get in touch with you."
          .formatted(orderId, caseId);
      default -> "Thank you for your feedback on order %s.".formatted(orderId);
    };
    outbox.send(job, "FEEDBACK", orderId, f.customerEmail(), template, text);
  }
}
