package com.example.orders.api;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.VariableInspector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(VariableController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class VariableApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private VariableInspector variables;
  @MockitoBean private OrderService orders;

  @Test
  void changingAVariableNeedsAScopeANameAndAValue() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getProcessInstanceKey()).thenReturn(10L);
    when(orders.get("ORD-1")).thenReturn(order);
    when(variables.set(10L, "ORD-1", 10L, "shippingAddress", "\"Main Street 1\"", "api"))
        .thenReturn(new VariableInspector.VariableView(2, "shippingAddress", "\"Main Street 1\"", false, true, null));
    mvc.perform(put("/orders/ORD-1/variables").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"scopeKey\": 10, \"name\": \"shippingAddress\", \"value\": \"\\\"Main Street 1\\\"\"}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("\"Main Street 1\""));
    mvc.perform(put("/orders/ORD-1/variables").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"scopeKey\": 10, \"name\": \"bad name\", \"value\": \"1\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(put("/orders/ORD-1/variables").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\": \"x\", \"value\": \"1\"}"))
        .andExpect(status().isBadRequest());
    verify(variables, never()).set(eq(10L), anyString(), anyLong(), eq("bad name"), anyString(), anyString());
  }
}
