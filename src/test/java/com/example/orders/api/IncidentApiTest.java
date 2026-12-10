package com.example.orders.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.IncidentGroups;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(IncidentController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class IncidentApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private IncidentGroups incidents;

  @Test
  void listsTheGroupsForSignedInUsers() throws Exception {
    when(incidents.overview()).thenReturn(new IncidentGroups.Overview(Instant.now(), 0, 0, 0, List.of(), false));
    mvc.perform(get("/ops/incidents").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.groups").isArray());
    verify(incidents).overview();
    mvc.perform(get("/ops/incidents")).andExpect(status().isUnauthorized());
  }
}
