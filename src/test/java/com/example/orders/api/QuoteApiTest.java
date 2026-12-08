package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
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
import com.example.orders.suppliers.QuoteConflictException;
import com.example.orders.suppliers.QuoteService;
import com.example.orders.suppliers.QuoteService.Answer;
import com.example.orders.suppliers.QuoteService.QuoteView;
import com.example.orders.suppliers.QuoteService.RfqView;
import com.example.orders.suppliers.RfqNotFoundException;
import com.example.orders.suppliers.SupplierPortal;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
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

/** Web layer of the supplier quotes API. */
@WebMvcTest(QuoteController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class QuoteApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private QuoteService quotes;
  @MockitoBean private SupplierPortal portal;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  private static RfqView rfq() {
    return new RfqView("RFQ-1", "MOUSE", 10, "ORDERED", 2, "CHEAPEST", "Nobody is waiting: lowest price", "ACME",
        "PO-1", Instant.now(), Instant.now(),
        List.of(new QuoteView("ACME", "ACME Wholesale", "ACCEPTED", new BigDecimal("5.00"), new BigDecimal("50.00"),
            20L, Instant.now(), Instant.now())));
  }

  @Test
  void listsAndShowsRequestsForQuotes() throws Exception {
    when(quotes.latest(null, 30)).thenReturn(List.of(rfq()));
    when(quotes.rfq("RFQ-1")).thenReturn(rfq());
    when(quotes.rfq("RFQ-NOPE")).thenThrow(new RfqNotFoundException("not found"));

    mvc.perform(get("/quotes").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].chosenSupplier").value("ACME"))
        .andExpect(jsonPath("$[0].quotes[0].total").value(50.0));
    mvc.perform(get("/quotes/RFQ-1").with(auth())).andExpect(status().isOk());
    mvc.perform(get("/quotes/RFQ-NOPE").with(auth())).andExpect(status().isNotFound());
    mvc.perform(get("/quotes")).andExpect(status().isUnauthorized());
  }

  @Test
  void aSupplierAnswers() throws Exception {
    when(portal.answer("RFQ-1", "CARGO", new BigDecimal("3.5"), Duration.ofSeconds(30)))
        .thenReturn(new Answer(true, rfq()));

    mvc.perform(post("/quotes/RFQ-1/CARGO").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"unitPrice\":3.5,\"leadTimeSeconds\":30}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.onTime").value(true))
        .andExpect(jsonPath("$.rfq.rfqId").value("RFQ-1"));
  }

  @Test
  void answersAreValidatedAndConflictsReported() throws Exception {
    mvc.perform(post("/quotes/RFQ-1/ACME").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"unitPrice\":0,\"leadTimeSeconds\":0}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.unitPrice").value("must be at least 0.01 EUR"))
        .andExpect(jsonPath("$.errors.leadTimeSeconds").value("must be at least 1 second"));
    verify(portal, never()).answer(anyString(), anyString(), any(), any());

    when(portal.answer(eq("RFQ-1"), eq("ACME"), any(), any())).thenThrow(new QuoteConflictException("already"));
    when(portal.answer(eq("RFQ-NOPE"), eq("ACME"), any(), any())).thenThrow(new RfqNotFoundException("nope"));
    String body = "{\"unitPrice\":5,\"leadTimeSeconds\":10}";
    mvc.perform(post("/quotes/RFQ-1/ACME").with(auth()).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isConflict());
    mvc.perform(post("/quotes/RFQ-NOPE/ACME").with(auth()).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isNotFound());
  }
}
