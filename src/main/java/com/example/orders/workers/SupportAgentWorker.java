package com.example.orders.workers;

import com.example.orders.process.SupportProcessService;
import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import com.example.orders.support.SupportConflictException;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Claude's tools in support-case-ai, and the steps around its AI Agent sub-process.
 *
 * <p>Each tool answers with toolCallResult, which the AI Agent connector sends back to Claude.
 * The connector creates toolCallResult as a local variable of each tool it activates, so two
 * tools running side by side each answer in their own scope.
 *
 * <p>The steps keep the same rules as a person's (SupportCaseService.request): a step the rules
 * refuse is answered with status REFUSED and the reason, not with an error, so Claude can choose
 * something else. Each step's id comes from the job key, so a job Camunda hands out again doesn't
 * refund twice.
 */
@Component
public class SupportAgentWorker {

  private static final Logger LOG = LoggerFactory.getLogger(SupportAgentWorker.class);

  static final String RESULT = "toolCallResult";

  private final SupportCaseService support;
  private final SupportProcessService process;

  public SupportAgentWorker(SupportCaseService support, SupportProcessService process) {
    this.support = support;
    this.process = process;
  }

  /** Tool "Look up the case". */
  @JobWorker(type = "support-ai-lookup")
  public Map<String, Object> lookUp(@Variable String caseId) {
    LOG.info("[support-ai-lookup] case={}", caseId);
    return Map.of(RESULT, support.facts(caseId));
  }

  /** Tool "Refund customer". */
  @JobWorker(type = "support-ai-refund")
  public Map<String, Object> refund(ActivatedJob job, @Variable String caseId, @Variable BigDecimal amount,
      @Variable String reason) {
    return Map.of(RESULT, step(job, caseId, SupportCaseService.REFUND, amount, reason));
  }

  /** Tool "Send replacement". */
  @JobWorker(type = "support-ai-replacement")
  public Map<String, Object> sendReplacement(ActivatedJob job, @Variable String caseId, @Variable String reason) {
    return Map.of(RESULT, step(job, caseId, SupportCaseService.REPLACEMENT, null, reason));
  }

  /** Tool "Send goodwill gift card". */
  @JobWorker(type = "support-ai-gift-card")
  public Map<String, Object> sendGiftCard(ActivatedJob job, @Variable String caseId, @Variable BigDecimal amount,
      @Variable String reason) {
    return Map.of(RESULT, step(job, caseId, SupportCaseService.GIFT_CARD, amount, reason));
  }

  /** Start listener of the tool "Call the customer" (a user task): records the call back. */
  @JobWorker(type = "support-ai-callback")
  public void callBack(ActivatedJob job, @Variable String caseId, @Variable String reason) {
    support.recordClaudeCall(caseId, actionId(job), reason);
    LOG.info("[support-ai-callback] case={} Claude asks for a call: {}", caseId, reason);
  }

  /** "Record the resolution": Claude's last answer closes the case. */
  @JobWorker(type = "support-ai-resolve")
  public Map<String, Object> resolve(@Variable String caseId, @Variable String claudeResolution) {
    SupportCaseEntity c = support.closeByClaude(caseId, claudeResolution);
    LOG.info("[support-ai-resolve] case={} resolution=\"{}\"", caseId, c.getResolution());
    return Map.of("resolution", c.getResolution());
  }

  /** "Hand the case to a person": Claude couldn't run, so support-case starts for the case. */
  @JobWorker(type = "support-ai-handover")
  public void handOver(@Variable String caseId) {
    SupportCaseEntity c = support.get(caseId);
    if (!c.isHandledByClaude()) {
      return; // handed over already: this job was handed out again
    }
    long key = process.startAfterHandOver(c);
    support.handOver(caseId, key);
    LOG.warn("[support-ai-handover] case={} Claude unavailable: a person handles it now (instance {})", caseId, key);
  }

  /** Records the step with the case's rules, runs it, and says how it went. */
  Map<String, Object> step(ActivatedJob job, String caseId, String kind, BigDecimal amount, String reason) {
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("step", kind);
    try {
      SupportActionEntity a = support.requestOnce(caseId, actionId(job), kind, amount, clip(reason));
      a = switch (kind) {
        case SupportCaseService.REFUND -> support.refund(a.getActionId());
        case SupportCaseService.REPLACEMENT -> support.sendReplacement(a.getActionId());
        case SupportCaseService.GIFT_CARD -> support.sendGiftCard(a.getActionId());
        default -> throw new IllegalArgumentException(kind);
      };
      answer.put("status", a.getStatus());
      if (a.getAmount() != null) {
        answer.put("amountEur", a.getAmount());
      }
      answer.put(SupportActionEntity.DONE.equals(a.getStatus()) ? "reference" : "reason", a.getResult());
    } catch (SupportConflictException refused) {
      answer.put("status", SupportActionEntity.REFUSED);
      answer.put("reason", refused.getMessage());
    }
    LOG.info("[support-ai] case={} {} {}: {}", caseId, kind, amount == null ? "" : amount, answer);
    return answer;
  }

  /** One step per job: Camunda keeps the job key when it hands a job out again. */
  static String actionId(ActivatedJob job) {
    return "ACT-AI-" + job.getKey();
  }

  private static String clip(String text) {
    return text == null || text.length() <= 500 ? text : text.substring(0, 499) + "…";
  }
}
