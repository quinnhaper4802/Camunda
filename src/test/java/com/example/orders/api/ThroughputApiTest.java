package com.example.orders.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.Throughput;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ThroughputController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class ThroughputApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private Throughput throughput;

  private void expect(String query, int code) throws Exception {
    mvc.perform(get("/ops/throughput/order-process" + query).with(httpBasic("api", "api-secret"))).andExpect(status().is(code));
  }

  @Test
  void windowAndTimeZoneAreChecked() throws Exception {
    expect("", 200);
    verify(throughput).report("order-process", Throughput.Window.WEEK, ZoneId.of("UTC"));
    expect("?window=DAY&zone=Europe/Berlin", 200);
    verify(throughput).report("order-process", Throughput.Window.DAY, ZoneId.of("Europe/Berlin"));
    expect("?window=YEAR", 400);
    expect("?zone=Mars/Base", 400);
    mvc.perform(get("/ops/throughput/order-process")).andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(throughput);
  }
}
