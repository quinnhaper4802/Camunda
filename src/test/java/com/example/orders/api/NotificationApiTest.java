package com.example.orders.api;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderService;
import com.example.orders.returns.ReturnService;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.support.SupportCaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(NotificationController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class NotificationApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private Outbox outbox;
  @MockitoBean private OrderService orders;
  @MockitoBean private ReturnService returns;
  @MockitoBean private SubscriptionService subscriptions;
  @MockitoBean private SupportCaseService cases;

  @Test
  void filtersAreChecked() throws Exception {
    mvc.perform(get("/notifications?subjectType=ORDER&template=ORDER_COMPLETED&limit=20").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    mvc.perform(get("/notifications?subjectType=PARCEL").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/notifications?template=<b>").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
    mvc.perform(get("/notifications?limit=201").with(httpBasic("api", "api-secret"))).andExpect(status().isBadRequest());
  }
}
