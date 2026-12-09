package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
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
import com.example.orders.ops.BulkActionService;
import com.example.orders.ops.BulkActionService.BulkView;
import com.example.orders.ops.BulkActionService.ItemView;
import com.example.orders.ops.BulkActionService.Result;
import com.example.orders.ops.BulkActionService.Skipped;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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

/** Bulk actions: validation and status codes. */
@WebMvcTest(BulkController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class BulkApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private BulkActionService bulk;

  private static final BulkView BATCH = new BulkView("99", "RETRY_INCIDENTS", "Retry incidents: 1 instance of 1 order",
      "api", Instant.parse("2026-12-09T10:00:00Z"), "PENDING", 1, 0, 0,
      List.of(new ItemView(7L, "ORD-1", "shipping-process", "PENDING", null)));

  private org.springframework.test.web.servlet.ResultActions postBulk(String body) throws Exception {
    return mvc.perform(post("/ops/bulk").with(httpBasic("api", "api-secret"))
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  @Test
  void startedBatchesAre202AndNothingToDoIs200() throws Exception {
    when(bulk.run(eq("RETRY_INCIDENTS"), eq(List.of("ORD-1", "ORD-2")), eq("api")))
        .thenReturn(new Result(List.of(BATCH), List.of(new Skipped("ORD-2", "No open incident."))));
    postBulk("{\"action\": \"RETRY_INCIDENTS\", \"orderIds\": [\"ORD-1\", \"ORD-2\"]}")
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.batches[0].batchOperationKey").value("99"))
        .andExpect(jsonPath("$.skipped[0].reason").value("No open incident."));

    when(bulk.run(eq("MOVE_TO_LATEST"), anyList(), anyString()))
        .thenReturn(new Result(List.of(), List.of(new Skipped("ORD-3", "Already on the newest version."))));
    postBulk("{\"action\": \"MOVE_TO_LATEST\", \"orderIds\": [\"ORD-3\"]}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.batches").isEmpty());
  }

  @Test
  void anActionAndOneToFiftyOrdersAreRequired() throws Exception {
    postBulk("{\"action\": \"CANCEL_EVERYTHING\", \"orderIds\": [\"ORD-1\"]}").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.action").exists());
    postBulk("{\"action\": \"RETRY_INCIDENTS\", \"orderIds\": []}").andExpect(status().isBadRequest());
    String many = IntStream.rangeClosed(1, 51).mapToObj(i -> "\"ORD-" + i + "\"").collect(Collectors.joining(","));
    postBulk("{\"action\": \"RETRY_INCIDENTS\", \"orderIds\": [" + many + "]}").andExpect(status().isBadRequest());
    verify(bulk, never()).run(anyString(), anyList(), anyString());
  }

  @Test
  void candidatesNeedAKnownKind() throws Exception {
    when(bulk.candidates(true, 20)).thenReturn(List.of());
    mvc.perform(get("/ops/bulk/candidates").with(httpBasic("api", "api-secret"))).andExpect(status().isOk());
    verify(bulk).candidates(true, 20);
    mvc.perform(get("/ops/bulk/candidates?kind=ALL").with(httpBasic("api", "api-secret")))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/ops/bulk/candidates?limit=500").with(httpBasic("api", "api-secret")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aBatchFromThisAppOr404() throws Exception {
    when(bulk.get("99")).thenReturn(BATCH);
    mvc.perform(get("/ops/bulk/99").with(httpBasic("api", "api-secret")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].orderId").value("ORD-1"));
    when(bulk.get("1")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "No bulk action 1 from this app."));
    mvc.perform(get("/ops/bulk/1").with(httpBasic("api", "api-secret"))).andExpect(status().isNotFound());
  }
}
