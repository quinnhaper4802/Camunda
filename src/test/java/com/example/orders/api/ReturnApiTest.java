package com.example.orders.api;

import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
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
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.ProcessStatus;
import com.example.orders.process.ReturnProcessService;
import com.example.orders.returns.ReturnConflictException;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnNotFoundException;
import com.example.orders.returns.ReturnService;
import com.example.orders.returns.ReturnStatus;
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

/** Web layer of the returns API: validation, status codes and the calls into Camunda. */
@WebMvcTest(ReturnController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class ReturnApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private ReturnService returns;
  @MockitoBean private ReturnProcessService process;
  @MockitoBean private OrderService orders;
  @MockitoBean private com.example.orders.returns.ReturnPhotoService photos;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  private static ReturnEntity ret(String id, ReturnStatus status, Long key) {
    ReturnEntity r = mock(ReturnEntity.class);
    when(r.getReturnId()).thenReturn(id);
    when(r.getOrderId()).thenReturn("ORD-1");
    when(r.getStatus()).thenReturn(status);
    when(r.getProcessInstanceKey()).thenReturn(key);
    return r;
  }

  @Test
  void requestingAReturnStartsTheProcess() throws Exception {
    ReturnEntity created = ret("RET-1", ReturnStatus.REQUESTED, null);
    OrderEntity order = mock(OrderEntity.class);
    when(returns.open("ORD-1", "WRONG_ITEM", "White, not black")).thenReturn(created);
    when(returns.get("RET-1")).thenReturn(created);
    when(orders.get("ORD-1")).thenReturn(order);
    when(process.start(created, order)).thenReturn(77L);

    mvc.perform(post("/orders/ORD-1/returns").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\": \"WRONG_ITEM\", \"comment\": \" White, not black \"}"))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", startsWith("/returns/RET-1")))
        .andExpect(jsonPath("$.returnId").value("RET-1"));
    verify(returns).attachProcess("RET-1", 77L);
  }

  @Test
  void invalidReasonReturns400() throws Exception {
    mvc.perform(post("/orders/ORD-1/returns").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\": \"BORED\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.reason").exists());
    verify(returns, never()).open(any(), any(), any());
  }

  @Test
  void returnNotAllowedReturns409AndStartsNothing() throws Exception {
    when(returns.open("ORD-1", "CHANGED_MIND", null))
        .thenThrow(new ReturnConflictException("The return window closed"));

    mvc.perform(post("/orders/ORD-1/returns").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\": \"CHANGED_MIND\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.title").value("Return not possible"));
    verify(process, never()).start(any(), any());
  }

  @Test
  void returnDetailsIncludeProcessStatus() throws Exception {
    ReturnEntity r = ret("RET-2", ReturnStatus.AWAITING_ITEM, 9L);
    when(returns.get("RET-2")).thenReturn(r);
    when(process.status(9L)).thenReturn(new ProcessStatus(true, "ACTIVE", false, List.of(), List.of(), null, null));

    mvc.perform(get("/returns/RET-2").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.return.status").value("AWAITING_ITEM"))
        .andExpect(jsonPath("$.process.state").value("ACTIVE"));
  }

  @Test
  void unknownReturnReturns404() throws Exception {
    when(returns.get("NOPE")).thenThrow(new ReturnNotFoundException("NOPE"));
    mvc.perform(get("/returns/NOPE").with(auth()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.title").value("Return not found"));
  }

  @Test
  void itemReceivedPublishesTheMessageThenUpdatesTheReturn() throws Exception {
    when(process.itemReceived("RET-3")).thenReturn(55L);

    mvc.perform(post("/returns/RET-3/item-received").with(auth()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.messageKey").value(55));
    var order = inOrder(returns, process);
    order.verify(returns).requireStatus("RET-3", ReturnStatus.AWAITING_ITEM, "receive the item of");
    order.verify(process).itemReceived("RET-3");
    order.verify(returns).markItemReceived("RET-3");
  }

  @Test
  void itemReceivedInTheWrongStatusReturns409() throws Exception {
    when(returns.requireStatus("RET-4", ReturnStatus.AWAITING_ITEM, "receive the item of"))
        .thenThrow(new ReturnConflictException("It is REFUNDED"));

    mvc.perform(post("/returns/RET-4/item-received").with(auth())).andExpect(status().isConflict());
    verify(process, never()).itemReceived(anyString());
  }

  @Test
  void inspectionCompletesTheUserTask() throws Exception {
    ReturnEntity r = ret("RET-5", ReturnStatus.INSPECTING, 12L);
    when(returns.requireStatus("RET-5", ReturnStatus.INSPECTING, "inspect")).thenReturn(r);

    mvc.perform(post("/returns/RET-5/inspection").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"accepted\": true, \"condition\": \"USED\", \"note\": \"\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    verify(process).inspect(12L, true, "USED", null);
  }

  @Test
  void inspectionNeedsADecisionAndAKnownCondition() throws Exception {
    mvc.perform(post("/returns/RET-5/inspection").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"condition\": \"BROKEN\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.accepted").exists())
        .andExpect(jsonPath("$.errors.condition").exists());
    verify(process, never()).inspect(any(), anyBoolean(), any(), any());
  }

  // ---------- Photos (Camunda document store) ----------

  private static final com.example.orders.returns.ReturnPhotoService.PhotoView PHOTO =
      new com.example.orders.returns.ReturnPhotoService.PhotoView("PH-1", "dent.png", "image/png", 68, "doc-1",
          "/returns/RET-5/photos/PH-1", java.time.Instant.parse("2026-12-09T10:00:00Z"));

  @Test
  void uploadingAPhotoReturns201WithItsUrl() throws Exception {
    byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    when(photos.add(org.mockito.ArgumentMatchers.eq("RET-5"), org.mockito.ArgumentMatchers.eq("dent.png"),
        any(byte[].class))).thenReturn(PHOTO);
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/returns/RET-5/photos")
            .file(new org.springframework.mock.web.MockMultipartFile("file", "dent.png", "image/png", png))
            .with(auth()))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/returns/RET-5/photos/PH-1"))
        .andExpect(jsonPath("$.documentId").value("doc-1"));
  }

  @Test
  void aPhotoIsServedAsAnImageThatBrowsersMustNotSniff() throws Exception {
    when(photos.content("RET-5", "PH-1")).thenReturn(
        new com.example.orders.returns.ReturnPhotoService.Content("image/png", "dent.png", new byte[] {1, 2, 3}));
    mvc.perform(get("/returns/RET-5/photos/PH-1").with(auth()))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "image/png"))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Content-Disposition", startsWith("inline")));
  }

  @Test
  void photoProblemsKeepTheirStatus() throws Exception {
    when(photos.add(anyString(), any(), any(byte[].class))).thenThrow(new com.example.orders.returns.PhotoProblemException(
        org.springframework.http.HttpStatus.BAD_REQUEST, "Only JPEG, PNG, GIF and WebP pictures can be attached."));
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/returns/RET-5/photos")
            .file(new org.springframework.mock.web.MockMultipartFile("file", "x.txt", "text/plain", "hello".getBytes()))
            .with(auth()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.title").value("Photo not possible"));
    when(photos.content("RET-5", "PH-9")).thenThrow(new com.example.orders.returns.PhotoProblemException(
        org.springframework.http.HttpStatus.GONE, "gone"));
    mvc.perform(get("/returns/RET-5/photos/PH-9").with(auth())).andExpect(status().isGone());
  }

  @Test
  void removingAPhotoReturns204AndAClosedReturnRefuses() throws Exception {
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/returns/RET-5/photos/PH-1")
            .with(auth()))
        .andExpect(status().isNoContent());
    verify(photos).delete("RET-5", "PH-1");
    org.mockito.Mockito.doThrow(new ReturnConflictException("Cannot remove photos from a return that is REFUNDED."))
        .when(photos).delete("RET-6", "PH-2");
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/returns/RET-6/photos/PH-2")
            .with(auth()))
        .andExpect(status().isConflict());
  }
}
