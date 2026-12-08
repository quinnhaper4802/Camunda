package com.example.orders.api;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.giftcards.GiftCardEntity;
import com.example.orders.giftcards.GiftCardNotFoundException;
import com.example.orders.giftcards.GiftCardService;
import com.example.orders.giftcards.GiftCardService.Entry;
import com.example.orders.giftcards.GiftCardService.GiftCardView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Web layer of the gift card API. */
@WebMvcTest(GiftCardController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class GiftCardApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private GiftCardService giftCards;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  private static GiftCardView view() {
    return new GiftCardView("GC-ABCD-EFGH", new BigDecimal("50.00"), new BigDecimal("20.00"), null, Instant.now(),
        List.of(new Entry("ISSUED", null, new BigDecimal("50.00"), Instant.now()),
            new Entry("REDEEMED", "ORD-1", new BigDecimal("-30.00"), Instant.now())));
  }

  @Test
  void issuingReturns201WithTheCode() throws Exception {
    GiftCardEntity card = Mockito.mock(GiftCardEntity.class);
    when(card.getCode()).thenReturn("GC-ABCD-EFGH");
    when(giftCards.issue(50.0, "mia@example.com")).thenReturn(card);
    when(giftCards.giftCard("GC-ABCD-EFGH")).thenReturn(view());

    mvc.perform(post("/gift-cards").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"amount\":50,\"recipientEmail\":\"mia@example.com\"}"))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/gift-cards/GC-ABCD-EFGH"))
        .andExpect(jsonPath("$.balance").value(20.0));
  }

  @Test
  void theValueMustBeBetween1And10000Eur() throws Exception {
    mvc.perform(post("/gift-cards").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"amount\":0.5,\"recipientEmail\":\"not-an-email\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.amount").value("must be at least 1 EUR"))
        .andExpect(jsonPath("$.errors.recipientEmail").exists());
    mvc.perform(post("/gift-cards").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"amount\":20000}"))
        .andExpect(status().isBadRequest());
    verify(giftCards, never()).issue(anyDouble(), any());
  }

  @Test
  void listGetAndLogin() throws Exception {
    when(giftCards.giftCards()).thenReturn(List.of(view()));
    when(giftCards.giftCard("GC-NOPE")).thenThrow(new GiftCardNotFoundException("GC-NOPE"));

    mvc.perform(get("/gift-cards").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].entries[1].orderId").value("ORD-1"));
    mvc.perform(get("/gift-cards/GC-NOPE").with(auth())).andExpect(status().isNotFound());
    mvc.perform(get("/gift-cards")).andExpect(status().isUnauthorized());
  }
}
