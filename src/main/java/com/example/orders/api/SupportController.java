package com.example.orders.api;

import com.example.orders.process.SupportProcessService;
import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import com.example.orders.support.SupportConflictException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API for support cases (starts support-case and picks steps in its ad-hoc sub-process).
 *
 * <ul>
 *   <li>POST /orders/{orderId}/support-cases: open a case about an order, handled by a person
 *       (support-case) or by Claude ("handler": "CLAUDE", support-case-ai)</li>
 *   <li>GET /support-cases: latest cases</li>
 *   <li>GET /support-cases/{id}: case, its steps, what is still allowed, live process status</li>
 *   <li>POST /support-cases/{id}/steps: start a step (refund, replacement, gift card, call back, close)</li>
 *   <li>POST /support-cases/{id}/call: the agent called the customer (completes the user task)</li>
 * </ul>
 */
@Validated
@RestController
public class SupportController {

  /** Body of POST /orders/{orderId}/support-cases. */
  public record OpenCaseRequest(
      @NotNull @Pattern(regexp = "DAMAGED_ITEM|LATE_DELIVERY|WRONG_ITEM|BILLING|OTHER",
          message = "must be DAMAGED_ITEM, LATE_DELIVERY, WRONG_ITEM, BILLING or OTHER") String topic,
      @NotBlank @Size(max = 500) String description,
      @Pattern(regexp = "PERSON|CLAUDE", message = "must be PERSON or CLAUDE") String handler) {

    /** Who picks the steps; a person if not given. */
    String handlerOrDefault() {
      return handler == null ? SupportCaseEntity.PERSON : handler;
    }
  }

  /** Body of POST /support-cases/{id}/steps. */
  public record StepRequest(
      @NotNull @Pattern(regexp = "REFUND|REPLACEMENT|GIFT_CARD|CALLBACK|CLOSE",
          message = "must be REFUND, REPLACEMENT, GIFT_CARD, CALLBACK or CLOSE") String kind,
      @DecimalMax("1000000") BigDecimal amount,
      @Size(max = 500) String note) {}

  /** Body of POST /support-cases/{id}/call. */
  public record CallRequest(@NotBlank @Size(max = 500) String note) {}

  public record CaseView(String caseId, String orderId, String customerEmail, Long processInstanceKey,
      String topic, String description, String status, String handler, String resolution, String lastNotification,
      Instant createdAt, Instant updatedAt, Instant closedAt) {
    static CaseView of(SupportCaseEntity c) {
      return new CaseView(c.getCaseId(), c.getOrderId(), c.getCustomerEmail(), c.getProcessInstanceKey(),
          c.getTopic(), c.getDescription(), c.getStatus(), c.getHandler(), c.getResolution(), c.getLastNotification(),
          c.getCreatedAt(), c.getUpdatedAt(), c.getClosedAt());
    }
  }

  public record StepView(String actionId, String kind, String status, BigDecimal amount, String note,
      String result, Instant createdAt, Instant finishedAt) {
    static StepView of(SupportActionEntity a) {
      return new StepView(a.getActionId(), a.getKind(), a.getStatus(), a.getAmount(), a.getNote(),
          a.getResult(), a.getCreatedAt(), a.getFinishedAt());
    }
  }

  private final SupportCaseService support;
  private final SupportProcessService process;

  public SupportController(SupportCaseService support, SupportProcessService process) {
    this.support = support;
    this.process = process;
  }

  @PostMapping("/orders/{orderId}/support-cases")
  public ResponseEntity<CaseView> open(@PathVariable String orderId, @Valid @RequestBody OpenCaseRequest request) {
    SupportCaseEntity c = support.open(orderId, request.topic(), request.description().trim(),
        request.handlerOrDefault());
    long processInstanceKey = process.start(c, SupportCaseService.initialSteps(c.getTopic()));
    support.attachProcess(c.getCaseId(), processInstanceKey);
    return ResponseEntity.created(URI.create("/support-cases/" + c.getCaseId()))
        .body(CaseView.of(support.get(c.getCaseId())));
  }

  @GetMapping("/support-cases")
  public List<CaseView> latest(@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
    return support.latest(limit).stream().map(CaseView::of).toList();
  }

  @GetMapping("/support-cases/{caseId}")
  public Map<String, Object> get(@PathVariable String caseId) {
    SupportCaseEntity c = support.get(caseId);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("case", CaseView.of(c));
    body.put("steps", support.actions(caseId).stream().map(StepView::of).toList());
    body.put("limits", support.limits(caseId));
    body.put("process", process.status(c.getProcessInstanceKey()));
    return body;
  }

  @PostMapping("/support-cases/{caseId}/steps")
  public ResponseEntity<StepView> startStep(@PathVariable String caseId, @Valid @RequestBody StepRequest request) {
    if (support.get(caseId).isHandledByClaude()) {
      // Claude's AI Agent sub-process decides what runs; a step started beside it would confuse it
      throw new SupportConflictException("Claude handles case " + caseId
          + ": it picks the steps. You can still log a call it asked for.");
    }
    String note = request.note() == null || request.note().isBlank() ? null : request.note().trim();
    SupportActionEntity action = support.request(caseId, request.kind(), request.amount(), note);
    Map<String, Object> variables = new HashMap<>();
    variables.put("actionId", action.getActionId());
    if (action.getAmount() != null) {
      variables.put("amount", action.getAmount());
    }
    try {
      process.activate(support.get(caseId).getProcessInstanceKey(), request.kind(), variables);
    } catch (RuntimeException e) {
      support.abandon(action.getActionId(), "Not started: " + e.getMessage());
      throw e;
    }
    return ResponseEntity.accepted().body(StepView.of(action));
  }

  @PostMapping("/support-cases/{caseId}/call")
  public ResponseEntity<Map<String, Object>> call(@PathVariable String caseId, @Valid @RequestBody CallRequest request) {
    SupportActionEntity call = support.requireOpenCall(caseId);
    process.completeCall(support.get(caseId).getProcessInstanceKey(), request.note().trim());
    support.recordCall(call.getActionId(), request.note().trim());
    return ResponseEntity.accepted().body(Map.of("caseId", caseId, "actionId", call.getActionId()));
  }
}
