package com.example.orders.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.DecisionInsights;
import com.example.orders.process.DecisionTrial;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DecisionController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class DecisionApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private DecisionInsights insights;
  @MockitoBean private DecisionTrial trial;

  @Test
  void theSampleIs1To300() throws Exception {
    mvc.perform(get("/ops/decisions/order-approval?sample=301").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/decisions/order-approval?sample=0").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/decisions/order-approval?sample=50").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
  }

  private void tryIt(String body, int code) throws Exception {
    mvc.perform(post("/ops/decisions/order-approval/try").with(httpBasic("api", "api-secret"))
        .contentType("application/json").content(body)).andExpect(status().is(code));
  }

  @Test
  void aTrialNeedsVariablesAndRealVersions() throws Exception {
    tryIt("{\"variables\": {\"amount\": 10}, \"version\": 2, \"compareWith\": 1}", 200);
    verify(trial).run("order-approval", 2, 1, Map.of("amount", 10));
    tryIt("{\"variables\": {}}", 200);
    verify(trial).run("order-approval", null, null, Map.of());
    tryIt("{}", 400);
    tryIt("{\"variables\": [1]}", 400);
    tryIt("{\"variables\": {}, \"version\": 0}", 400);
    mvc.perform(post("/ops/decisions/order-approval/try").contentType("application/json").content("{\"variables\": {}}"))
        .andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(trial);
  }

  @Test
  void theFormCanStartFromAnOrder() throws Exception {
    mvc.perform(get("/ops/decisions/order-approval/try?orderId=ORD-1").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    verify(trial).form("order-approval", "ORD-1");
    mvc.perform(get("/ops/decisions/order-approval/try?orderId=a b").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
  }
}
