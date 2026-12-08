package com.example.orders.api;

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
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.process.RecallProcessService;
import com.example.orders.recall.RecallConflictException;
import com.example.orders.recall.RecallEntity;
import com.example.orders.recall.RecallNotFoundException;
import com.example.orders.recall.RecallService;
import com.example.orders.recall.RecallService.RecallView;
import io.camunda.client.api.command.ClientException;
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

/** Web layer of the recall API. */
@WebMvcTest(RecallController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class RecallApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private RecallService recalls;
  @MockitoBean private RecallProcessService process;

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }

  private static RecallView view(String status) {
    return new RecallView("RC-1", "SKU-1", "Mouse", "Battery", status, 7L, null, List.of(), null,
        List.of(), Instant.now(), null);
  }

  private static RecallEntity entity() {
    RecallEntity recall = Mockito.mock(RecallEntity.class);
    when(recall.getRecallId()).thenReturn("RC-1");
    return recall;
  }

  @Test
  void recallStartsTheProcessAndReturns202() throws Exception {
    RecallEntity recall = entity();
    when(recalls.create("SKU-1", "Battery")).thenReturn(recall);
    when(process.start(recall)).thenReturn(7L);
    when(recalls.recall("RC-1")).thenReturn(view("IN_PROGRESS"));

    mvc.perform(post("/inventory/SKU-1/recall").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\":\" Battery \"}"))
        .andExpect(status().isAccepted())
        .andExpect(header().string("Location", "/recalls/RC-1"))
        .andExpect(jsonPath("$.status").value("IN_PROGRESS"));
    verify(recalls).attachProcess("RC-1", 7L);
  }

  @Test
  void recallNeedsAReason() throws Exception {
    mvc.perform(post("/inventory/SKU-1/recall").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\":\"  \"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.reason").exists());
    verify(recalls, never()).create(any(), any());
  }

  @Test
  void unknownOrAlreadyRecalledProduct() throws Exception {
    when(recalls.create("NOPE", "x")).thenThrow(new ProductNotFoundException("NOPE"));
    when(recalls.create("SKU-2", "x")).thenThrow(new RecallConflictException("Product SKU-2 was already recalled."));

    mvc.perform(post("/inventory/NOPE/recall").with(auth()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"reason\":\"x\"}")).andExpect(status().isNotFound());
    mvc.perform(post("/inventory/SKU-2/recall").with(auth()).contentType(MediaType.APPLICATION_JSON)
        .content("{\"reason\":\"x\"}")).andExpect(status().isConflict());
    verify(process, never()).start(any());
  }

  @Test
  void camundaDownUndoesTheRecall() throws Exception {
    RecallEntity recall = entity();
    when(recalls.create("SKU-1", "Battery")).thenReturn(recall);
    when(process.start(recall)).thenThrow(new ClientException("unavailable"));

    mvc.perform(post("/inventory/SKU-1/recall").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\":\"Battery\"}"))
        .andExpect(status().isBadGateway());
    verify(recalls).abort("RC-1");
  }

  @Test
  void listAndGet() throws Exception {
    when(recalls.recalls()).thenReturn(List.of(view("COMPLETED")));
    when(recalls.recall("RC-NOPE")).thenThrow(new RecallNotFoundException("RC-NOPE"));

    mvc.perform(get("/recalls").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].recallId").value("RC-1"));
    mvc.perform(get("/recalls/RC-NOPE").with(auth())).andExpect(status().isNotFound());
  }
}
