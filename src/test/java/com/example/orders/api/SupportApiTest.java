package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.ProcessStatus;
import com.example.orders.process.SupportProcessService;
import com.example.orders.support.SupportActionEntity;
import com.example.orders.support.SupportCaseEntity;
import com.example.orders.support.SupportCaseService;
import com.example.orders.support.SupportConflictException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Support case API: opening a case, starting steps in the ad-hoc sub-process, the call. */
@WebMvcTest(SupportController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class SupportApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private SupportCaseService support;
  @MockitoBean private SupportProcessService process;

  private final SupportCaseEntity supportCase = mock(SupportCaseEntity.class);

  @BeforeEach
  void aCase() {
    when(supportCase.getCaseId()).thenReturn("CASE-1");
    when(supportCase.getOrderId()).thenReturn("ORD-1");
    when(supportCase.getTopic()).thenReturn("LATE_DELIVERY");
    when(supportCase.getStatus()).thenReturn(SupportCaseEntity.OPEN);
    when(supportCase.getProcessInstanceKey()).thenReturn(77L);
    when(support.get("CASE-1")).thenReturn(supportCase);
  }

  private static SupportActionEntity step(String id, String kind, BigDecimal amount) {
    SupportActionEntity a = mock(SupportActionEntity.class);
    when(a.getActionId()).thenReturn(id);
    when(a.getKind()).thenReturn(kind);
    when(a.getStatus()).thenReturn(SupportActionEntity.REQUESTED);
    when(a.getAmount()).thenReturn(amount);
    return a;
  }

  @Test
  void openingACaseStartsTheProcessWithItsFirstSteps() throws Exception {
    when(support.open("ORD-1", "LATE_DELIVERY", "Still not here", SupportCaseEntity.PERSON)).thenReturn(supportCase);
    when(process.start(supportCase, List.of(SupportCaseService.CALLBACK))).thenReturn(77L);

    mvc.perform(post("/orders/ORD-1/support-cases").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"topic\":\"LATE_DELIVERY\",\"description\":\"  Still not here \"}"))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/support-cases/CASE-1"))
        .andExpect(jsonPath("$.caseId").value("CASE-1"));
    verify(support).attachProcess("CASE-1", 77L);
  }

  @Test
  void anUnknownTopicOrNoDescriptionIsRejected() throws Exception {
    mvc.perform(post("/orders/ORD-1/support-cases").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"topic\":\"ANGRY\",\"description\":\"\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.topic").exists())
        .andExpect(jsonPath("$.errors.description").exists());
    verify(support, never()).open(any(), any(), any(), any());
  }

  @Test
  void aStepIsRecordedThenActivatedWithItsOwnVariables() throws Exception {
    SupportActionEntity refund = step("ACT-1", SupportCaseService.REFUND, new BigDecimal("15.00"));
    when(support.request("CASE-1", "REFUND", new BigDecimal("15"), null)).thenReturn(refund);

    mvc.perform(post("/support-cases/CASE-1/steps").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"REFUND\",\"amount\":15}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.actionId").value("ACT-1"));
    verify(process).activate(77L, "REFUND", Map.of("actionId", "ACT-1", "amount", new BigDecimal("15.00")));
  }

  @Test
  void aStepTheRulesDoNotAllowIsA409() throws Exception {
    when(support.request(eq("CASE-1"), eq("REFUND"), any(), isNull()))
        .thenThrow(new SupportConflictException("At most 40.00 EUR of order ORD-1 can still be refunded."));

    mvc.perform(post("/support-cases/CASE-1/steps").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"REFUND\",\"amount\":50}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("At most 40.00 EUR of order ORD-1 can still be refunded."));
    verify(process, never()).activate(any(), any(), anyMap());
  }

  @Test
  void aStepCamundaCouldNotStartIsAbandoned() throws Exception {
    SupportActionEntity close = step("ACT-2", SupportCaseService.CLOSE, null);
    when(support.request("CASE-1", "CLOSE", null, "Sorted")).thenReturn(close);
    doThrow(new SupportConflictException("The case was closed in Camunda just now."))
        .when(process).activate(eq(77L), eq("CLOSE"), anyMap());

    mvc.perform(post("/support-cases/CASE-1/steps").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"CLOSE\",\"note\":\"Sorted\"}"))
        .andExpect(status().isConflict());
    verify(support).abandon("ACT-2", "Not started: The case was closed in Camunda just now.");
  }

  @Test
  void theCallCompletesTheUserTaskAndIsRecorded() throws Exception {
    SupportActionEntity call = step("ACT-3", SupportCaseService.CALLBACK, null);
    when(support.requireOpenCall("CASE-1")).thenReturn(call);

    mvc.perform(post("/support-cases/CASE-1/call").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"note\":\"Parcel is with the neighbour\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.actionId").value("ACT-3"));
    verify(process).completeCall(77L, "Parcel is with the neighbour");
    verify(support).recordCall("ACT-3", "Parcel is with the neighbour");
  }

  @Test
  void theCaseShowsItsStepsLimitsAndProcess() throws Exception {
    SupportActionEntity refund = step("ACT-1", SupportCaseService.REFUND, new BigDecimal("15.00"));
    when(support.actions("CASE-1")).thenReturn(List.of(refund));
    when(support.limits("CASE-1")).thenReturn(
        new SupportCaseService.Limits(new BigDecimal("85.00"), new BigDecimal("50.00"), true, false));
    when(process.status(77L)).thenReturn(ProcessStatus.unavailable("not yet"));

    mvc.perform(get("/support-cases/CASE-1").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.case.caseId").value("CASE-1"))
        .andExpect(jsonPath("$.steps[0].kind").value("REFUND"))
        .andExpect(jsonPath("$.limits.refundable").value(85.00))
        .andExpect(jsonPath("$.limits.canReplace").value(true))
        .andExpect(jsonPath("$.process.available").value(false));
  }

  @Test
  void aCaseCanBeHandedToClaude() throws Exception {
    when(supportCase.getHandler()).thenReturn(SupportCaseEntity.CLAUDE);
    when(support.open("ORD-1", "DAMAGED_ITEM", "Cracked screen", SupportCaseEntity.CLAUDE)).thenReturn(supportCase);
    when(process.start(eq(supportCase), any())).thenReturn(78L);

    mvc.perform(post("/orders/ORD-1/support-cases").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"topic\":\"DAMAGED_ITEM\",\"description\":\"Cracked screen\",\"handler\":\"CLAUDE\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.handler").value("CLAUDE"));
    verify(support).attachProcess("CASE-1", 78L);
  }

  @Test
  void anUnknownHandlerIsRejected() throws Exception {
    mvc.perform(post("/orders/ORD-1/support-cases").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"topic\":\"OTHER\",\"description\":\"x\",\"handler\":\"ROBOT\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.handler").exists());
  }

  @Test
  void nobodyPicksStepsBesideClaude() throws Exception {
    when(supportCase.isHandledByClaude()).thenReturn(true);

    mvc.perform(post("/support-cases/CASE-1/steps").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"REFUND\",\"amount\":15}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("Claude handles case CASE-1")));
    verify(support, never()).request(any(), any(), any(), any());
    verify(process, never()).activate(any(), any(), anyMap());
  }

  @Test
  void requiresLogin() throws Exception {
    mvc.perform(get("/support-cases")).andExpect(status().isUnauthorized());
  }
}
