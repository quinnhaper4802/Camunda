package com.example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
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
import com.example.orders.order.OrderConflictException;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import com.example.orders.process.ProcessStatus;
import com.example.orders.promotions.PromotionService;
import com.example.orders.returns.ReturnService;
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

/** Web layer only: controller, validation, security and error responses. No Camunda, no database. */
@WebMvcTest(OrderController.class)
@Import({SecurityConfig.class, com.example.orders.process.OrderPlacement.class})
@EnableConfigurationProperties(AppProperties.class)
class OrderApiTest {

  private static final String VALID_ORDER = """
      {"customerEmail": "ana@example.com", "amount": 250.0,
       "items": [{"sku": "SKU-1", "quantity": 2}]}
      """;

  @Autowired private MockMvc mvc;
  @MockitoBean private OrderService orders;
  @MockitoBean private OrderProcessService process;
  @MockitoBean private InventoryService inventory;
  @MockitoBean private ReturnService returns;
  @MockitoBean private PromotionService promotions;
  @MockitoBean private com.example.orders.giftcards.GiftCardService giftCards;

  @Test
  void requestsWithoutCredentialsAreRejected() throws Exception {
    mvc.perform(get("/orders")).andExpect(status().isUnauthorized());
    mvc.perform(get("/orders").with(httpBasic("api", "wrong"))).andExpect(status().isUnauthorized());
  }

  @Test
  void healthIsPublic() throws Exception {
    // Actuator isn't part of this test slice (so 404), but security must not ask for credentials
    mvc.perform(get("/actuator/health"))
        .andExpect(result -> assertThat(result.getResponse().getStatus()).isNotEqualTo(401));
  }

  @Test
  void placingAnOrderStartsTheProcess() throws Exception {
    OrderEntity order = new OrderEntity("ORD-1", "api", "ana@example.com", "STANDARD",
        new BigDecimal("250.00"));
    when(orders.register(any(), any(), eq("api"), eq("ana@example.com"), eq("STANDARD"), eq(250.0)))
        .thenReturn(order);
    when(process.start(any(), eq("api"), any())).thenReturn(42L);
    when(orders.recordShippingRequest(any(), eq("DE"), eq(false))).thenReturn(order); // no country given: Germany

    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON).content(VALID_ORDER))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", startsWith("/orders/ORD-")))
        .andExpect(jsonPath("$.orderId").value("ORD-1"))
        .andExpect(jsonPath("$.status").value("RECEIVED"));

    verify(process).start(any(), eq("api"), any());
    verify(orders).register(any(), isNull(), eq("api"), any(), any(), any());
    verify(orders).register(any(), eq(42L), eq("api"), any(), any(), any());
    verify(orders).recordShippingRequest(any(), eq("DE"), eq(false));
  }

  @Test
  void aShippingCountryMustBeTwoLetters() throws Exception {
    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"shippingCountry\": \"Germany\", " + VALID_ORDER.strip().substring(1)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.shippingCountry").exists());
    verify(process, never()).start(any(), any(), any());
  }

  @Test
  void invalidOrderReturns400WithFieldErrors() throws Exception {
    String invalid = """
        {"customerEmail": "not-an-email", "amount": -5, "customerTier": "GOLD", "items": []}
        """;
    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON).content(invalid))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.customerEmail").exists())
        .andExpect(jsonPath("$.errors.amount").exists())
        .andExpect(jsonPath("$.errors.customerTier").exists())
        .andExpect(jsonPath("$.errors.items").exists());
    verify(process, never()).start(any(), any(), any());
  }

  @Test
  void unknownGiftCardReturns400AndStartsNothing() throws Exception {
    org.mockito.Mockito.doThrow(new com.example.orders.giftcards.InvalidGiftCardException("unknown gift card GC-NOPE"))
        .when(giftCards).check("gc-nope");
    String order = """
        {"customerEmail": "ana@example.com", "amount": 25.0, "giftCardCode": "gc-nope",
         "items": [{"sku": "SKU-1", "quantity": 1}]}
        """;

    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON).content(order))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.giftCardCode").value("unknown gift card GC-NOPE"));
    verify(process, never()).start(any(), any(), any());
  }

  @Test
  void unusablePromoCodeReturns400AndStartsNothing() throws Exception {
    when(promotions.check(eq("SUMMER15"), any())).thenReturn(
        new PromotionService.CodeCheck("SUMMER15", false, "This promo code expired on 31 Aug 2026", null));
    String order = """
        {"customerEmail": "ana@example.com", "amount": 250.0, "promoCode": "SUMMER15",
         "items": [{"sku": "SKU-1", "quantity": 2}]}
        """;

    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON).content(order))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.promoCode").value("This promo code expired on 31 Aug 2026"));
    verify(orders, never()).register(any(), any(), any(), any(), any(), any());
    verify(process, never()).start(any(), any(), any());
  }

  @Test
  void recalledProductReturns400AndStartsNothing() throws Exception {
    when(inventory.recalledAmong(any())).thenReturn(java.util.List.of("SKU-1"));
    String order = """
        {"customerEmail": "ana@example.com", "amount": 250.0,
         "items": [{"sku": "SKU-1", "quantity": 2}]}
        """;

    mvc.perform(post("/orders").with(auth()).contentType(MediaType.APPLICATION_JSON).content(order))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.items").value("Product SKU-1 was recalled and can't be ordered."));
    verify(process, never()).start(any(), any(), any());
  }

  @Test
  void statsComeFromTheDatabase() throws Exception {
    when(orders.stats()).thenReturn(new com.example.orders.order.OrderStats(250, 10, 200, 40,
        new java.math.BigDecimal("12345.60"), java.util.Map.of(OrderStatus.COMPLETED, 200L)));
    mvc.perform(get("/orders/stats").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(250))
        .andExpect(jsonPath("$.revenue").value(12345.60))
        .andExpect(jsonPath("$.byStatus.COMPLETED").value(200));
  }

  @Test
  void limitOutOfRangeReturns400() throws Exception {
    mvc.perform(get("/orders").param("limit", "500").with(auth())).andExpect(status().isBadRequest());
  }

  @Test
  void unknownOrderReturns404() throws Exception {
    when(orders.get("NOPE")).thenThrow(new OrderNotFoundException("NOPE"));
    mvc.perform(get("/orders/NOPE").with(auth()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.title").value("Order not found"));
  }

  @Test
  void orderDetailsIncludeProcessStatus() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getOrderId()).thenReturn("ORD-2");
    when(order.getStatus()).thenReturn(OrderStatus.PAID);
    when(order.getProcessInstanceKey()).thenReturn(7L);
    when(orders.get("ORD-2")).thenReturn(order);
    when(process.status(7L)).thenReturn(
        new ProcessStatus(true, "ACTIVE", false, List.of(), List.of(), null, null));

    mvc.perform(get("/orders/ORD-2").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.order.orderId").value("ORD-2"))
        .andExpect(jsonPath("$.process.state").value("ACTIVE"))
        .andExpect(jsonPath("$.returns").isArray());
  }

  @Test
  void addressChangeIsSentToTheRunningOrder() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.PAID);
    when(order.getProcessInstanceKey()).thenReturn(5L);
    when(orders.get("ORD-A1")).thenReturn(order);
    when(process.requestAddressChange("ORD-A1", "New Road 5")).thenReturn(77L);

    mvc.perform(post("/orders/ORD-A1/address").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"address\": \"New Road 5\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.messageKey").value(77));
  }

  @Test
  void addressChangeAfterHandOverIs409AndBlankIs400() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.SHIPPED);
    when(order.getTrackingNumber()).thenReturn("TRK-9");
    when(orders.get("ORD-A2")).thenReturn(order);

    mvc.perform(post("/orders/ORD-A2/address").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"address\": \"New Road 5\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("Cannot change the address: The parcel is already with the carrier (tracking TRK-9)"));
    mvc.perform(post("/orders/ORD-A2/address").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"address\": \" \"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.address").exists());
    verify(process, never()).requestAddressChange(any(), any());
  }

  @Test
  void cancellingAFinishedOrderReturns409() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.COMPLETED);
    when(orders.get("ORD-3")).thenReturn(order);

    mvc.perform(post("/orders/ORD-3/cancel").with(auth())).andExpect(status().isConflict());
    verify(process, never()).cancel(any());
  }

  @Test
  void cancellingARunningOrderPublishesTheMessage() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.PAID);
    when(orders.get("ORD-4")).thenReturn(order);
    when(process.cancel("ORD-4")).thenReturn(99L);

    mvc.perform(post("/orders/ORD-4/cancel").with(auth()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.messageKey").value(99));
  }

  @Test
  void camundaFailureReturns502() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.SHIPPED);
    when(orders.get("ORD-5")).thenReturn(order);
    when(process.confirmDelivery("ORD-5")).thenThrow(new ClientException("Camunda is down"));

    mvc.perform(post("/orders/ORD-5/delivery-confirmed").with(auth()))
        .andExpect(status().isBadGateway());
    verify(process, never()).status(anyLong());
  }

  @Test
  void approvalCompletesTheUserTask() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.RECEIVED);
    when(order.getProcessInstanceKey()).thenReturn(5L);
    when(orders.get("ORD-6")).thenReturn(order);

    mvc.perform(post("/orders/ORD-6/approval").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"approved\": true, \"comment\": \"Known customer\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.approved").value(true));
    verify(process).decideApproval(5L, true, "Known customer", null);
  }

  @Test
  void approvalPassesTheApproverAndADenialBecomes409() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.RECEIVED);
    when(order.getProcessInstanceKey()).thenReturn(9L);
    when(orders.get("ORD-9")).thenReturn(order);
    org.mockito.Mockito.doThrow(new OrderConflictException("Anna already decided round 1 of this order"))
        .when(process).decideApproval(9L, true, null, "Anna");

    mvc.perform(post("/orders/ORD-9/approval").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"approved\": true, \"approver\": \"Anna\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detail").value("Anna already decided round 1 of this order"));
  }

  @Test
  void approverNameIsLimitedTo60Characters() throws Exception {
    mvc.perform(post("/orders/ORD-6/approval").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"approved\": true, \"approver\": \"" + "x".repeat(61) + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.approver").exists());
  }

  @Test
  void approvalWithoutDecisionReturns400() throws Exception {
    mvc.perform(post("/orders/ORD-6/approval").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"comment\": \"forgot the decision\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.approved").exists());
  }

  @Test
  void approvalWhenNoTaskIsOpenReturns409() throws Exception {
    OrderEntity order = mock(OrderEntity.class);
    when(order.getStatus()).thenReturn(OrderStatus.PAID);
    when(order.getProcessInstanceKey()).thenReturn(8L);
    when(orders.get("ORD-7")).thenReturn(order);
    org.mockito.Mockito.doThrow(new OrderConflictException("not waiting for approval"))
        .when(process).decideApproval(8L, false, null, null);

    mvc.perform(post("/orders/ORD-7/approval").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"approved\": false}"))
        .andExpect(status().isConflict());
  }

  private static org.springframework.test.web.servlet.request.RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }
}
