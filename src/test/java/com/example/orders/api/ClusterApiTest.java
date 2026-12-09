package com.example.orders.api;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.ClusterInfo;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ClusterController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class ClusterApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private ClusterInfo cluster;

  @Test
  void needsTheApiUserAndReportsAnUnreachableCluster() throws Exception {
    when(cluster.report()).thenReturn(new ClusterInfo.Report(Instant.now(), false, "DOWN", 3, "Connection refused",
        null, null, null, null, List.of(), List.of(), List.of(), null,
        List.of(new ClusterInfo.Warning("bad", "Camunda doesn't answer"))));
    mvc.perform(get("/ops/cluster")).andExpect(status().isUnauthorized());
    mvc.perform(get("/ops/cluster").with(httpBasic("api", "api-secret"))).andExpect(status().isOk())
        .andExpect(jsonPath("$.reachable").value(false))
        .andExpect(jsonPath("$.warnings[0].level").value("bad"));
  }
}
