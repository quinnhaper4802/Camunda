package com.example.orders.api;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.process.Timeline;
import com.example.orders.returns.ReturnService;
import com.example.orders.support.SupportCaseService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(TimelineController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class TimelineApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private Timeline timeline;
  @MockitoBean private OrderService orders;
  @MockitoBean private ReturnService returns;
  @MockitoBean private SupportCaseService cases;

  @Test
  void anOrdersTimelineAnd404ForAnUnknownOrder() throws Exception {
    OrderEntity order = Mockito.mock(OrderEntity.class);
    when(order.getProcessInstanceKey()).thenReturn(7L);
    when(orders.get("ORD-1")).thenReturn(order);
    when(timeline.of(7L)).thenReturn(new Timeline.View(true, null, List.of(), List.of(), List.of()));
    mvc.perform(get("/orders/ORD-1/timeline").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true));
    when(orders.get("NOPE")).thenThrow(new OrderNotFoundException("NOPE"));
    mvc.perform(get("/orders/NOPE/timeline").with(httpBasic("api", "api-secret"))).andExpect(status().isNotFound());
  }
}
