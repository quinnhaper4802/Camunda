package com.example.orders.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.stockreport.StockReportProperties;
import com.example.orders.stockreport.StockReportService;
import com.example.orders.stockreport.StockReportService.Finding;
import com.example.orders.stockreport.StockReportService.Kind;
import com.example.orders.stockreport.StockReportService.ReportView;
import com.example.orders.stockreport.StockReportTrigger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Stock report API: the latest reports and "Run report now". */
@WebMvcTest(StockReportController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class StockReportApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private StockReportService reports;
  @MockitoBean private StockReportTrigger trigger;
  @MockitoBean private StockReportProperties properties;

  @Test
  void listsTheScheduleAndTheLatestReports() throws Exception {
    when(properties.slowAfter()).thenReturn(Duration.ofHours(1));
    when(reports.latest()).thenReturn(List.of(new ReportView("SR-1", "schedule", null, 7L, 12, 1,
        List.of(new Finding(Kind.OUT_OF_STOCK, "SKU-9", "Thing: out of stock, not reordered yet")),
        Instant.parse("2026-12-08T12:00:00Z"), null)));

    mvc.perform(get("/stock-reports").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.schedule").value("R/PT5M"))
        .andExpect(jsonPath("$.slowAfter").value("PT1H"))
        .andExpect(jsonPath("$.reports[0].reportId").value("SR-1"))
        .andExpect(jsonPath("$.reports[0].lines[0].kind").value("OUT_OF_STOCK"));
  }

  @Test
  void runNowPublishesTheMessageAsTheLoggedInUser() throws Exception {
    when(trigger.requestReport("api")).thenReturn(42L);
    mvc.perform(post("/stock-reports").with(httpBasic("api", "api-secret")))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.messageKey").value(42));
    verify(trigger).requestReport("api");
  }

  @Test
  void requiresLogin() throws Exception {
    mvc.perform(post("/stock-reports")).andExpect(status().isUnauthorized());
  }
}
