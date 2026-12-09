package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.process.ShippingDecision;
import com.example.orders.process.ShippingDecision.Choice;
import com.example.orders.process.ShippingDecision.Explanation;
import com.example.orders.process.ShippingDecision.Step;
import com.example.orders.process.ShippingDecision.Value;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Shipping carrier decisions: quote and an order's explanation. */
@WebMvcTest(ShippingController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class ShippingApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private ShippingDecision decision;
  @MockitoBean private OrderService orders;

  private static final Explanation EU_LARGE = new Explanation(
      new Choice("DHL", "Europaket", new BigDecimal("19.9"), 4),
      List.of(new Step("parcelSize", "Parcel size", List.of(new Value("Units in the order", "7")), "Rule_Large", 3,
              List.of(new Value("Parcel size", "\"LARGE\""))),
          new Step("shippingZone", "Shipping zone", List.of(new Value("Destination country", "\"NL\"")), "Rule_ZoneEu", 2,
              List.of(new Value("Zone", "\"EU\"")))));

  @Test
  void quotesWithTheCountryInCapitals() throws Exception {
    when(decision.quote(eq("NL"), eq(false), any())).thenReturn(EU_LARGE);
    mvc.perform(post("/shipping/quote").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"shippingCountry\": \"nl\", \"items\": [{\"sku\": \"SKU-1\", \"quantity\": 7}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.choice.carrier").value("DHL"))
        .andExpect(jsonPath("$.decisions[0].ruleId").value("Rule_Large"));
  }

  @Test
  void noCountryMeansGermany() throws Exception {
    when(decision.quote(eq("DE"), eq(true), any())).thenReturn(EU_LARGE);
    mvc.perform(post("/shipping/quote").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"expressShipping\": true, \"items\": [{\"sku\": \"SKU-1\", \"quantity\": 1}]}"))
        .andExpect(status().isOk());
    verify(decision).quote(eq("DE"), eq(true), any());
  }

  @Test
  void aQuoteNeedsItemsAndATwoLetterCountry() throws Exception {
    mvc.perform(post("/shipping/quote").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"shippingCountry\": \"DE\", \"items\": []}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/shipping/quote").with(httpBasic("api", "api-secret")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"shippingCountry\": \"Deutschland\", \"items\": [{\"sku\": \"SKU-1\", \"quantity\": 1}]}"))
        .andExpect(status().isBadRequest());
    verify(decision, never()).quote(anyString(), anyBoolean(), any());
  }

  @Test
  void explainsWhatWasDecidedForAnOrder() throws Exception {
    OrderEntity order = org.mockito.Mockito.mock(OrderEntity.class);
    when(order.getProcessInstanceKey()).thenReturn(5L);
    when(orders.get("ORD-1")).thenReturn(order);
    when(decision.forOrder(5L)).thenReturn(Optional.of(EU_LARGE));
    mvc.perform(get("/orders/ORD-1/shipping-decision").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decided").value(true))
        .andExpect(jsonPath("$.choice.cost").value(19.9))
        .andExpect(jsonPath("$.decisions[1].outputs[0].value").value("\"EU\""));
  }

  @Test
  void beforeShippingThereIsNothingToExplain() throws Exception {
    OrderEntity order = org.mockito.Mockito.mock(OrderEntity.class);
    when(order.getProcessInstanceKey()).thenReturn(6L);
    when(orders.get("ORD-2")).thenReturn(order);
    when(decision.forOrder(6L)).thenReturn(Optional.empty());
    mvc.perform(get("/orders/ORD-2/shipping-decision").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decided").value(false))
        .andExpect(jsonPath("$.note").exists());
    when(orders.get("ORD-X")).thenThrow(new OrderNotFoundException("ORD-X"));
    mvc.perform(get("/orders/ORD-X/shipping-decision").with(httpBasic("api", "api-secret")))
        .andExpect(status().isNotFound());
  }
}
