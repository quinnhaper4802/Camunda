package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.process.PromotionDecision;
import com.example.orders.promotions.PromoCodeNotFoundException;
import com.example.orders.promotions.PromotionService;
import com.example.orders.promotions.PromotionService.Pricing;
import com.example.orders.promotions.PromotionService.PromoCodeView;
import com.example.orders.promotions.PromotionService.Promotion;
import io.camunda.client.api.command.ClientException;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Web layer of the promotions API. */
@WebMvcTest(PromotionController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class PromotionApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private PromotionService promotions;
  @MockitoBean private PromotionDecision decision;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  @Test
  void quoteEvaluatesTheDecisionAndAddsTheCode() throws Exception {
    List<Promotion> vip = List.of(new Promotion("VIP10", "PERCENT", BigDecimal.TEN, "VIP: 10% off"));
    when(decision.automaticPromotions(eq("VIP"), eq(120.0), any())).thenReturn(vip);
    when(promotions.quote(any(), eq(vip), eq("SAVE20"))).thenReturn(new Pricing(new BigDecimal("120.00"),
        new BigDecimal("32.00"), new BigDecimal("88.00"), List.of("VIP: 10% off", "SAVE20"), "SAVE20", "APPLIED"));

    mvc.perform(post("/promotions/quote").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"customerTier\":\"VIP\",\"amount\":120,\"items\":[{\"sku\":\"SKU-1\",\"quantity\":1}],\"promoCode\":\"SAVE20\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(88.00))
        .andExpect(jsonPath("$.promoCodeStatus").value("APPLIED"));
  }

  @Test
  void quoteNeedsAValidOrder() throws Exception {
    mvc.perform(post("/promotions/quote").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"amount\":-1,\"items\":[]}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.amount").exists())
        .andExpect(jsonPath("$.errors.items").exists());
    verify(decision, never()).automaticPromotions(any(), anyDouble(), any());
  }

  @Test
  void quoteWhenCamundaIsDownReturns502() throws Exception {
    when(decision.automaticPromotions(any(), anyDouble(), any())).thenThrow(new ClientException("down"));
    mvc.perform(post("/promotions/quote").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"amount\":50,\"items\":[{\"sku\":\"SKU-1\",\"quantity\":1}]}"))
        .andExpect(status().isBadGateway());
  }

  @Test
  void savingACodeValidatesTheBody() throws Exception {
    mvc.perform(put("/promo-codes/HALF").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"description\":\"\",\"type\":\"PERCENT\",\"value\":150,\"active\":true}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.description").exists())
        .andExpect(jsonPath("$.errors.percentInRange").exists());
    verify(promotions, never()).save(any(), any(), any(), any(), any(), any(), any(), any(Boolean.class));
  }

  @Test
  void savingACodeStoresIt() throws Exception {
    when(promotions.save(eq("HALF"), eq("Half price"), eq("PERCENT"), any(), any(), any(), eq(5), eq(true)))
        .thenReturn(new PromoCodeView("HALF", "Half price", "PERCENT", new BigDecimal("50.00"),
            BigDecimal.ZERO, null, 5, 0, true, "ACTIVE"));

    mvc.perform(put("/promo-codes/HALF").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"description\":\" Half price \",\"type\":\"PERCENT\",\"value\":50,\"maxRedemptions\":5,\"active\":true}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
  }

  @Test
  void invalidCodeInThePathReturns400AndUnknownCodeReturns404() throws Exception {
    mvc.perform(put("/promo-codes/BAD_CODE").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"description\":\"x\",\"type\":\"FIXED\",\"value\":5,\"active\":true}"))
        .andExpect(status().isBadRequest());

    when(promotions.code("NOPE")).thenThrow(new PromoCodeNotFoundException("NOPE"));
    mvc.perform(get("/promo-codes/NOPE").with(auth()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.title").value("Promo code not found"));
  }
}
