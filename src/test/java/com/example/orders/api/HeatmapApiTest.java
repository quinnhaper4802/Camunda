package com.example.orders.api;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.ops.OpsConflictException;
import com.example.orders.process.HeatmapService;
import com.example.orders.process.HeatmapService.Heatmap;
import com.example.orders.process.HeatmapService.Step;
import com.example.orders.process.HeatmapService.Waiting;
import com.example.orders.process.HeatmapService.Window;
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

/** Process heatmap API. */
@WebMvcTest(HeatmapController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class HeatmapApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private HeatmapService heatmaps;

  @Test
  void countsPerStepForTheChosenWindow() throws Exception {
    when(heatmaps.heatmap("order-process", Window.DAY)).thenReturn(new Heatmap("order-process", Window.DAY, 20,
        List.of(20, 19), 12, 1, List.of(
            new Step("UserTask_ApproveOrder", "Approve order", "userTask", 3, 0, 9, 1, Instant.parse("2026-12-09T10:00:00Z"), true),
            new Step("Task_ShipOrder", null, null, 1, 1, 0, 0, Instant.parse("2026-12-01T10:00:00Z"), false))));
    mvc.perform(get("/ops/heatmap/order-process?window=DAY").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.instances").value(12))
        .andExpect(jsonPath("$.steps[0].here").value(3))
        .andExpect(jsonPath("$.steps[1].onLatest").value(false));
  }

  @Test
  void anUnknownWindowIsRejected() throws Exception {
    mvc.perform(get("/ops/heatmap/order-process?window=WEEK").with(httpBasic("api", "api-secret")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void anUnknownProcessIsAConflict() throws Exception {
    when(heatmaps.heatmap("nope", Window.RUNNING)).thenThrow(new OpsConflictException("Unknown process nope."));
    mvc.perform(get("/ops/heatmap/nope").with(httpBasic("api", "api-secret")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("Unknown process nope."));
  }

  @Test
  void whoWaitsAtAStep() throws Exception {
    when(heatmaps.waiting("order-process", "UserTask_ApproveOrder", 10)).thenReturn(List.of(
        new Waiting(7L, "ORD-1", Instant.parse("2026-12-09T10:00:00Z"), false)));
    mvc.perform(get("/ops/heatmap/order-process/steps/UserTask_ApproveOrder").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.instances[0].orderId").value("ORD-1"));
    mvc.perform(get("/ops/heatmap/order-process/steps/X?limit=500").with(httpBasic("api", "api-secret")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theDiagramIsTheBpmnXml() throws Exception {
    when(heatmaps.diagram("order-process")).thenReturn("<definitions/>");
    mvc.perform(get("/ops/heatmap/order-process/diagram").with(httpBasic("api", "api-secret"))
            .accept(MediaType.APPLICATION_XML))
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_XML))
        .andExpect(content().string("<definitions/>"));
  }

  @Test
  void needsALogin() throws Exception {
    mvc.perform(get("/ops/heatmap/order-process")).andExpect(status().isUnauthorized());
  }
}
