package com.example.orders.workers;

import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Service tasks of support-case. The steps inside the ad-hoc sub-process get their action id as
 * a local variable of their activation; the outcome goes to the database, not into process
 * variables, because job results are written to the process instance's root scope, where two
 * refunds running side by side would overwrite each other's result.
 */
@Component
public class SupportWorker {

  private static final Logger LOG = LoggerFactory.getLogger(SupportWorker.class);

  private final SupportCaseService support;

  public SupportWorker(SupportCaseService support) {
    this.support = support;
  }

  @JobWorker(type = "support-refund")
  public void refund(@Variable String actionId) {
    log("support-refund", support.refund(actionId));
  }

  @JobWorker(type = "support-replacement")
  public void sendReplacement(@Variable String actionId) {
    log("support-replacement", support.sendReplacement(actionId));
  }

  @JobWorker(type = "support-gift-card")
  public void sendGiftCard(@Variable String actionId) {
    log("support-gift-card", support.sendGiftCard(actionId));
  }

  /** "Close case": caseClosed = true fulfils the ad-hoc sub-process's completion condition. */
  @JobWorker(type = "support-close")
  public Map<String, Object> close(@Variable String actionId) {
    SupportCaseEntity c = support.close(actionId);
    LOG.info("[support-close] case={} resolution=\"{}\"", c.getCaseId(), c.getResolution());
    return Map.of("caseClosed", true, "resolution", c.getResolution());
  }

  /** "Tell customer: ..." tasks, told apart by the "template" header. */
  @JobWorker(type = "support-notify")
  public void notifyCustomer(@Variable String caseId, @Variable String customerEmail, @Variable String topic,
      @CustomHeaders Map<String, String> headers) {
    String template = headers.getOrDefault("template", "GENERIC");
    String text = switch (template) {
      case "CASE_OPENED" -> "We're looking into your request %s. We'll get back to you soon.".formatted(caseId);
      case "CASE_CLOSED" -> "Your request %s is resolved: %s".formatted(caseId, support.get(caseId).getResolution());
      default -> "Update on your request %s.".formatted(caseId);
    };
    // In a real app: send an email here (with the job key as deduplication id)
    support.recordNotification(caseId, template);
    LOG.info("[support-notify] to={} topic={} template={} text=\"{}\"", customerEmail, topic, template, text);
  }

  private static void log(String type, SupportActionEntity a) {
    LOG.info("[{}] case={} action={} {} {}", type, a.getCaseId(), a.getActionId(), a.getStatus(),
        a.getResult() == null ? "" : a.getResult());
  }
}
