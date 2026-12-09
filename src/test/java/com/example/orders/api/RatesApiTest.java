package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.shipping.ShippingRates;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(RatesController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class RatesApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private ShippingRates rates;

  private org.springframework.test.web.servlet.ResultActions putRates(String body) throws Exception {
    return mvc.perform(put("/shipping/rates").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  @Test
  void deployingNeedsABaseVersionAndAtLeastOneRule() throws Exception {
    when(rates.update(eq(3), anyList(), eq("Fuel"), eq("api"))).thenReturn(new ShippingRates.Rates(4, 44L, List.of()));
    putRates("{\"baseVersion\": 3, \"note\": \"Fuel\", \"rules\": [{\"ruleId\": \"Rule_DomesticSmall\", \"cost\": 5.25}]}")
        .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(4));
    putRates("{\"rules\": [{\"ruleId\": \"Rule_DomesticSmall\", \"cost\": 5.25}]}").andExpect(status().isBadRequest());
    putRates("{\"baseVersion\": 3, \"rules\": []}").andExpect(status().isBadRequest());
    verify(rates, never()).update(anyInt(), anyList(), eq(null), anyString());
  }

  @Test
  void aConflictIs409AndTheDmnDownloadsAsAFile() throws Exception {
    when(rates.restore(eq(2), eq(3), any(), eq("api"))).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "changed"));
    mvc.perform(post("/shipping/rates/versions/2/restore").with(httpBasic("api", "api-secret"))
        .contentType(MediaType.APPLICATION_JSON).content("{\"baseVersion\": 3}")).andExpect(status().isConflict());
    when(rates.currentXml()).thenReturn("<definitions/>");
    mvc.perform(get("/shipping/rates/dmn").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"shipping-carrier.dmn\""));
  }
}
