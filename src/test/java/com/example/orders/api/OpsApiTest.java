package com.example.orders.api;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.ops.OpsConflictException;
import com.example.orders.ops.RepairService;
import com.example.orders.ops.RepairService.LogEntry;
import com.example.orders.ops.RepairService.MigrationReport;
import com.example.orders.ops.RepairService.Refusal;
import com.example.orders.process.OpsProcessService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Operator repair and migration API. */
@WebMvcTest(OpsController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class OpsApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private RepairService repairs;
  @MockitoBean private OpsProcessService ops;

  private static LogEntry entry(String action) {
    return new LogEntry("REP-1", "ORD-1", "shipping-process", 5L, action, "done", "api", Instant.now());
  }

  @Test
  void carriesOutARepairInTheOperatorsName() throws Exception {
    when(repairs.repair("ORD-1", "RETRY_SHIPPING", "api")).thenReturn(entry("RETRY_SHIPPING"));
    mvc.perform(post("/orders/ORD-1/repair").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"RETRY_SHIPPING\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.operator").value("api"))
        .andExpect(jsonPath("$.action").value("RETRY_SHIPPING"));
  }

  @Test
  void aRepairThatDoesNotFitIsAConflictWithTheReason() throws Exception {
    when(repairs.repair("ORD-1", "MOVE_TO_LATEST", "api"))
        .thenThrow(new OpsConflictException("The order already runs on the newest version (20)."));
    mvc.perform(post("/orders/ORD-1/repair").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"MOVE_TO_LATEST\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("The order already runs on the newest version (20)."));
  }

  @Test
  void anUnknownRepairIsRejectedBeforeAnythingHappens() throws Exception {
    mvc.perform(post("/orders/ORD-1/repair").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"DELETE_EVERYTHING\"}"))
        .andExpect(status().isBadRequest());
    verify(repairs, never()).repair(anyString(), anyString(), anyString());
  }

  @Test
  void migratesABatchAndReportsRefusals() throws Exception {
    when(repairs.migrate("order-process", 1, 25, "api")).thenReturn(new MigrationReport("order-process", 1, 20, 0,
        List.of(new Refusal(7L, null, "No mapping instruction defined for active element with id 'Task_ShipOrder'.")),
        7));
    mvc.perform(post("/ops/migrations").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"processId\":\"order-process\",\"fromVersion\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.moved").value(0))
        .andExpect(jsonPath("$.refused[0].reason").value(org.hamcrest.Matchers.startsWith("No mapping")))
        .andExpect(jsonPath("$.stillRunning").value(7));
  }

  @Test
  void aMigrationBatchIsCapped() throws Exception {
    mvc.perform(post("/ops/migrations").with(httpBasic("api", "api-secret"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"processId\":\"order-process\",\"fromVersion\":1,\"limit\":5000}"))
        .andExpect(status().isBadRequest());
    verify(repairs, never()).migrate(anyString(), anyInt(), anyInt(), anyString());
  }

  @Test
  void listsVersionsAndTheLog() throws Exception {
    when(ops.processes()).thenReturn(List.of(new OpsProcessService.ProcessInfo("order-process", 20, 99L, 3,
        List.of(new OpsProcessService.VersionInfo(20, 99L, 1), new OpsProcessService.VersionInfo(6, 66L, 2)))));
    when(repairs.latest(eq(30))).thenReturn(List.of(entry("MIGRATED")));
    mvc.perform(get("/ops/processes").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].versions[1].running").value(2));
    mvc.perform(get("/ops/log").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.entries[0].action").value("MIGRATED"));
  }

  @Test
  void needsALogin() throws Exception {
    mvc.perform(get("/ops/processes")).andExpect(status().isUnauthorized());
  }
}
