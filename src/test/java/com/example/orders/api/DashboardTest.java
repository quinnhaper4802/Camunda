package com.example.orders.api;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import com.example.orders.promotions.PromotionService;
import com.example.orders.returns.ReturnService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** The web dashboard: login, static files, config endpoint and cross-site request protection. */
@WebMvcTest({DashboardController.class, OrderController.class})
@Import({SecurityConfig.class, com.example.orders.process.OrderPlacement.class})
@EnableConfigurationProperties(AppProperties.class)
class DashboardTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private OrderService orders;
  @MockitoBean private OrderProcessService process;
  @MockitoBean private InventoryService inventory;
  @MockitoBean private ReturnService returns;
  @MockitoBean private PromotionService promotions;
  @MockitoBean private com.example.orders.giftcards.GiftCardService giftCards;

  @Test
  void dashboardAsksTheBrowserToLogIn() throws Exception {
    mvc.perform(get("/"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", containsString("Basic")));
  }

  @Test
  void dashboardIsServedAfterLogin() throws Exception {
    mvc.perform(get("/").with(auth()))
        .andExpect(status().isOk())
        .andExpect(forwardedUrl("index.html"));
    mvc.perform(get("/index.html").with(auth()))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Order desk")))
        .andExpect(header().string("Content-Security-Policy", containsString("default-src 'self'")));
    mvc.perform(get("/dashboard.js").with(auth())).andExpect(status().isOk());
    mvc.perform(get("/dashboard.css").with(auth())).andExpect(status().isOk());
  }

  @Test
  void configHasTheCamundaLinks() throws Exception {
    mvc.perform(get("/dashboard/config").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.operateUrl").value("http://localhost:8080/operate"))
        .andExpect(jsonPath("$.tasklistUrl").value("http://localhost:8080/tasklist"))
        .andExpect(jsonPath("$.webhookUrl").value("http://localhost:8086/inbound/new-order"));
  }

  @Test
  void crossSiteWritesAreBlockedEvenWithValidCredentials() throws Exception {
    runningOrder("ORD-1");

    mvc.perform(post("/orders/ORD-1/cancel").with(auth()).header("Sec-Fetch-Site", "cross-site"))
        .andExpect(status().isForbidden());
    mvc.perform(post("/orders/ORD-1/cancel").with(auth()).header("Sec-Fetch-Site", "same-site"))
        .andExpect(status().isForbidden());
    mvc.perform(post("/orders/ORD-1/cancel").with(auth()).header("Origin", "http://evil.example"))
        .andExpect(status().isForbidden());

    verify(process, never()).cancel(any());
  }

  @Test
  void sameOriginAndApiClientWritesAreAllowed() throws Exception {
    runningOrder("ORD-2");

    mvc.perform(post("/orders/ORD-2/cancel").with(auth()).header("Sec-Fetch-Site", "same-origin"))
        .andExpect(status().isAccepted());
    mvc.perform(post("/orders/ORD-2/cancel").with(auth()).header("Origin", "http://localhost"))
        .andExpect(status().isAccepted());
    mvc.perform(post("/orders/ORD-2/cancel").with(auth())) // curl / PowerShell: no browser headers
        .andExpect(status().isAccepted());
  }

  @Test
  void crossSiteReadsStillWork() throws Exception {
    mvc.perform(get("/dashboard/config").with(auth()).header("Sec-Fetch-Site", "cross-site"))
        .andExpect(status().isOk());
  }

  private void runningOrder(String orderId) {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.PAID);
    when(orders.get(orderId)).thenReturn(order);
  }

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }
}
