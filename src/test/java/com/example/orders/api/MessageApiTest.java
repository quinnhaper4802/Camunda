package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderService;
import com.example.orders.process.MessageSubscriptions;
import com.example.orders.returns.ReturnService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(MessageController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class MessageApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private MessageSubscriptions messages;
  @MockitoBean private OrderService orders;
  @MockitoBean private ReturnService returns;

  @Test
  void sendingAMessageNeedsANameAndAKey() throws Exception {
    when(messages.correlate(eq("DeliveryConfirmed"), eq("ORD-1"), any(), eq("api")))
        .thenReturn(new MessageSubscriptions.Correlated("DeliveryConfirmed", "ORD-1", 5, 77, "shipping-process", "ORD-1"));
    mvc.perform(post("/ops/messages/correlate").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"messageName\": \"DeliveryConfirmed\", \"correlationKey\": \" ORD-1 \"}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.processInstanceKey").value(77));
    mvc.perform(post("/ops/messages/correlate").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"messageName\": \"DeliveryConfirmed\", \"correlationKey\": \"\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/ops/messages/correlate").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"messageName\": \"bad name\", \"correlationKey\": \"x\"}"))
        .andExpect(status().isBadRequest());
    verify(messages, never()).correlate(eq("bad name"), anyString(), any(), anyString());
  }
}
