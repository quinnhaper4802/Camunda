package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
import com.example.orders.inventory.InventoryService;
import com.example.orders.model.OrderItem;
import com.example.orders.process.SubscriptionProcessService;
import com.example.orders.subscriptions.InvalidIntervalException;
import com.example.orders.subscriptions.SubscriptionConflictException;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionNotFoundException;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.subscriptions.SubscriptionService.SubscriptionView;
import com.example.orders.subscriptions.SubscriptionStatus;
import io.camunda.client.api.command.ClientException;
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

/** Web layer of the subscription API. */
@WebMvcTest(SubscriptionController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class SubscriptionApiTest {

  private static final String BODY = """
      {"customerEmail":"mia@example.com","amount":30,"items":[{"sku":"COFFEE","quantity":1}],
       "interval":"P7D","deliveries":3}""";

  @Autowired private MockMvc mvc;
  @MockitoBean private SubscriptionService subscriptions;
  @MockitoBean private SubscriptionProcessService process;
  @MockitoBean private InventoryService inventory;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  private static SubscriptionView view(String status) {
    return new SubscriptionView("SUB-1", "mia@example.com", "STANDARD", List.of(new OrderItem("COFFEE", 1)),
        new BigDecimal("30.00"), "VISA", "PT168H", 3, status, null, Instant.now(), 0, 0, 0, 7L,
        Instant.now(), null, List.of());
  }

  private static SubscriptionEntity entity() {
    SubscriptionEntity s = Mockito.mock(SubscriptionEntity.class);
    when(s.getSubscriptionId()).thenReturn("SUB-1");
    return s;
  }

  @Test
  void subscribingStartsTheProcessAndReturns201() throws Exception {
    SubscriptionEntity s = entity();
    when(inventory.recalledAmong(anyList())).thenReturn(List.of());
    when(subscriptions.create(eq("mia@example.com"), any(), anyList(), anyDouble(), any(), eq("P7D"), eq(3)))
        .thenReturn(s);
    when(process.start(eq(s), anyList())).thenReturn(7L);
    when(subscriptions.subscription("SUB-1")).thenReturn(view(SubscriptionStatus.ACTIVE));

    mvc.perform(post("/subscriptions").with(auth()).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/subscriptions/SUB-1"))
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    verify(subscriptions).attachProcess("SUB-1", 7L);
  }

  @Test
  void invalidRequestsAreRejectedBeforeAnythingStarts() throws Exception {
    mvc.perform(post("/subscriptions").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"customerEmail\":\"nope\",\"amount\":0,\"items\":[],\"interval\":\"\",\"deliveries\":0}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.customerEmail").exists())
        .andExpect(jsonPath("$.errors.items").exists())
        .andExpect(jsonPath("$.errors.interval").exists())
        .andExpect(jsonPath("$.errors.deliveries").exists());
    verify(process, never()).start(any(), anyList());
  }

  @Test
  void aTooShortIntervalIsA400OnTheIntervalField() throws Exception {
    when(inventory.recalledAmong(anyList())).thenReturn(List.of());
    when(subscriptions.create(anyString(), any(), anyList(), anyDouble(), any(), anyString(), any()))
        .thenThrow(new InvalidIntervalException("must be between 30 seconds (PT30S) and 366 days (P366D)"));

    mvc.perform(post("/subscriptions").with(auth()).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.interval").value("must be between 30 seconds (PT30S) and 366 days (P366D)"));
  }

  @Test
  void aRecalledProductCantBeSubscribedTo() throws Exception {
    when(inventory.recalledAmong(anyList())).thenReturn(List.of("COFFEE"));

    mvc.perform(post("/subscriptions").with(auth()).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.items").exists());
    verify(subscriptions, never()).create(any(), any(), any(), anyDouble(), any(), any(), any());
  }

  @Test
  void camundaDownForgetsTheSubscription() throws Exception {
    SubscriptionEntity s = entity();
    when(inventory.recalledAmong(anyList())).thenReturn(List.of());
    when(subscriptions.create(anyString(), any(), anyList(), anyDouble(), any(), anyString(), any())).thenReturn(s);
    when(process.start(eq(s), anyList())).thenThrow(new ClientException("unavailable"));

    mvc.perform(post("/subscriptions").with(auth()).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadGateway());
    verify(subscriptions).abort("SUB-1");
  }

  @Test
  void anActionIsRecordedThenSentAsAMessage() throws Exception {
    when(process.request("SUB-1", SubscriptionStatus.PAUSE)).thenReturn(42L);

    mvc.perform(post("/subscriptions/SUB-1/pause").with(auth()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.action").value("PAUSE"))
        .andExpect(jsonPath("$.messageKey").value(42));
    verify(subscriptions).requestAction("SUB-1", SubscriptionStatus.PAUSE);
  }

  @Test
  void anActionThatDoesntFitIs409AndNothingIsSent() throws Exception {
    when(subscriptions.requestAction("SUB-1", SubscriptionStatus.RESUME))
        .thenThrow(new SubscriptionConflictException("Cannot resume subscription SUB-1: it is ACTIVE."));

    mvc.perform(post("/subscriptions/SUB-1/resume").with(auth()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("Cannot resume subscription SUB-1: it is ACTIVE."));
    verify(process, never()).request(any(), any());
  }

  @Test
  void aMessageThatCantBeSentClearsTheRequest() throws Exception {
    when(process.request("SUB-1", SubscriptionStatus.CANCEL)).thenThrow(new ClientException("unavailable"));

    mvc.perform(post("/subscriptions/SUB-1/cancel").with(auth())).andExpect(status().isBadGateway());
    verify(subscriptions).clearAction("SUB-1", SubscriptionStatus.CANCEL);
  }

  @Test
  void listAndGet() throws Exception {
    when(subscriptions.subscriptions()).thenReturn(List.of(view(SubscriptionStatus.PAUSED)));
    when(subscriptions.subscription("SUB-NOPE")).thenThrow(new SubscriptionNotFoundException("SUB-NOPE"));

    mvc.perform(get("/subscriptions").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].subscriptionId").value("SUB-1"))
        .andExpect(jsonPath("$[0].interval").value("PT168H"));
    mvc.perform(get("/subscriptions/SUB-NOPE").with(auth())).andExpect(status().isNotFound());
    mvc.perform(post("/subscriptions/SUB-1/skip")).andExpect(status().isUnauthorized());
  }
}
