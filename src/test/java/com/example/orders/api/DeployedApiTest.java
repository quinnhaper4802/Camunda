package com.example.orders.api;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.DeployedResources;
import com.example.orders.process.DeployedResources.File;
import com.example.orders.process.DeployedResources.Type;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(DeployedController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class DeployedApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private DeployedResources resources;

  @Test
  void aVersionIsAlwaysADownload() throws Exception {
    when(resources.file(Type.PROCESS, 7L)).thenReturn(new File("order-process-v1.bpmn", Type.PROCESS, "<a>é</a>"));
    when(resources.file(Type.PROCESS, 8L)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "Nothing"));
    mvc.perform(get("/ops/resources/PROCESS/7").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"order-process-v1.bpmn\""))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(content().contentTypeCompatibleWith("application/xml"))
        .andExpect(content().bytes("<a>é</a>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    mvc.perform(get("/ops/resources/PROCESS/8").with(httpBasic("api", "api-secret"))).andExpect(status().isNotFound());
    mvc.perform(get("/ops/resources/SCRIPT/7").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/resources").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    mvc.perform(get("/ops/resources")).andExpect(status().isUnauthorized());
  }
}
