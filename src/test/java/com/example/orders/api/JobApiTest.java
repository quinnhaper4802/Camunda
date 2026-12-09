package com.example.orders.api;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.JobMonitor;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(JobController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class JobApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private JobMonitor monitor;

  @Test
  void aJobTypesLatestJobsAndValidation() throws Exception {
    when(monitor.detail("io.camunda:http-json:1", 25)).thenReturn(new JobMonitor.TypeDetail("io.camunda:http-json:1", null, List.of()));
    mvc.perform(get("/ops/jobs/io.camunda:http-json:1").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.type").value("io.camunda:http-json:1"));
    mvc.perform(get("/ops/jobs/ship-order?limit=101").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/jobs/a b").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    verify(monitor, never()).detail(anyString(), org.mockito.ArgumentMatchers.eq(101));
  }
}
