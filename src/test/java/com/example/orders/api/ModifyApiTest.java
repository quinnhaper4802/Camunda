package com.example.orders.api;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderService;
import com.example.orders.process.StepMover;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ModifyController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class ModifyApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private StepMover mover;
  @MockitoBean private OrderService orders;

  private void expect(String body, int code) throws Exception {
    mvc.perform(post("/orders/ORD-1/modify").with(httpBasic("api", "api-secret"))
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().is(code));
  }

  @Test
  void theRequestIsChecked() throws Exception {
    org.mockito.Mockito.when(orders.get("ORD-1")).thenReturn(org.mockito.Mockito.mock(com.example.orders.order.OrderEntity.class));
    expect("{\"instanceKey\": 1, \"activate\": \"Task_ShipOrder\", \"terminate\": [2]}", 200);
    expect("{\"activate\": \"Task_ShipOrder\"}", 400);
    expect("{\"instanceKey\": 1}", 400);
    expect("{\"instanceKey\": 1, \"activate\": \"<script>\"}", 400);
    expect("{\"instanceKey\": 1, \"activate\": \"A\", \"terminate\": [" + "1,".repeat(50) + "1]}", 400);
  }
}
