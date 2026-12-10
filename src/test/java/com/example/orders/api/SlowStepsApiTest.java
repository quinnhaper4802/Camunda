package com.example.orders.api;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.SlowSteps;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(SlowStepsController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class SlowStepsApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private SlowSteps slowSteps;

  private void expect(String query, int code) throws Exception {
    mvc.perform(get("/ops/slow-steps" + query).with(httpBasic("api", "api-secret"))).andExpect(status().is(code));
  }

  @Test
  void theFactorIsChecked() throws Exception {
    expect("", 200);
    verify(slowSteps).overview(2.0);
    expect("?factor=3.04", 200);
    verify(slowSteps).overview(3.0);
    expect("?factor=1", 400);
    expect("?factor=11", 400);
    expect("?factor=NaN", 400);
    expect("?factor=abc", 400);
    mvc.perform(get("/ops/slow-steps")).andExpect(status().isUnauthorized());
  }
}
