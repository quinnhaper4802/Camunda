package com.example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderExport;
import com.example.orders.order.OrderExport.Filter;
import com.example.orders.order.OrderExport.Group;
import java.io.Writer;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(OrderExportController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class OrderExportApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private OrderExport export;

  private void expect(String path, int code) throws Exception {
    mvc.perform(get(path).with(httpBasic("api", "api-secret"))).andExpect(status().is(code));
  }

  @Test
  void theFileIsACsvDownloadAndTheDaysAreInTheCallersTimeZone() throws Exception {
    when(export.write(any(), any(), any())).thenAnswer(call -> {
      call.getArgument(2, Writer.class).write("order_id\r\n");
      return 0;
    });
    byte[] body = mvc.perform(get("/orders/export.csv?status=failed&q=ana&from=2026-12-01&to=2026-12-02&zone=America/New_York")
            .with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", containsString("text/csv")))
        .andExpect(header().string("Content-Disposition", containsString("attachment; filename=\"orders-failed-")))
        .andReturn().getResponse().getContentAsByteArray();
    assertThat(new String(body, java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("\uFEFForder_id\r\n");

    ArgumentCaptor<Filter> filter = ArgumentCaptor.forClass(Filter.class);
    verify(export).write(filter.capture(), eq(ZoneId.of("America/New_York")), any());
    assertThat(filter.getValue()).isEqualTo(new Filter(Group.FAILED, "ana",
        Instant.parse("2026-12-01T05:00:00Z"), Instant.parse("2026-12-03T05:00:00Z")));
  }

  @Test
  void theCountUsesTheSameFilter() throws Exception {
    when(export.count(any())).thenReturn(7L);
    mvc.perform(get("/orders/export/count?status=running").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.orders").value(7));
  }

  @Test
  void wrongFiltersAreRefused() throws Exception {
    for (String path : new String[] {"/orders/export.csv", "/orders/export/count"}) {
      expect(path + "?status=nope", 400);
      expect(path + "?from=yesterday", 400);
      expect(path + "?from=2026-12-02&to=2026-12-01", 400);
      expect(path + "?zone=Mars/Base", 400);
      expect(path + "?q=" + "x".repeat(101), 400);
      mvc.perform(get(path)).andExpect(status().isUnauthorized());
    }
  }
}
