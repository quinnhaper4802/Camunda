package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.InstanceFinder;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(FindController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class FindApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private InstanceFinder finder;

  @Test
  void parametersAreChecked() throws Exception {
    mvc.perform(get("/ops/find?name=customerEmail&value=anna&match=CONTAINS&state=ACTIVE&processId=order-process&limit=10")
        .with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    verify(finder).find(eq("customerEmail"), eq("anna"), eq(InstanceFinder.Match.CONTAINS),
        eq(ProcessInstanceState.ACTIVE), eq("order-process"), eq(10));
    mvc.perform(get("/ops/find").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/find?value=x&match=FUZZY").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/find?value=x&state=SLEEPING").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/ops/find?value=x&limit=101").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
  }
}
