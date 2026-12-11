package com.example.orders.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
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
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.inventory.NotReorderableException;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.inventory.RestockTrigger;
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

/** Inventory API: listing, saving products with validation, and manual restock. */
@WebMvcTest(InventoryController.class)
@Import(SecurityConfig.class)
@EnableConfigurationProperties(AppProperties.class)
class InventoryApiTest {

  private static final ProductView MOUSE = new ProductView("SKU-1", "Mouse", 8, 2, 10, 50, false, "LOW", 0);

  @Autowired private MockMvc mvc;
  @MockitoBean private InventoryService inventory;
  @MockitoBean private RestockTrigger restock;

  @Test
  void listsProducts() throws Exception {
    when(inventory.products()).thenReturn(List.of(MOUSE));
    mvc.perform(get("/inventory").with(auth()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].sku").value("SKU-1"))
        .andExpect(jsonPath("$[0].status").value("LOW"))
        .andExpect(jsonPath("$[0].reserved").value(2));
  }

  @Test
  void requiresLogin() throws Exception {
    mvc.perform(get("/inventory")).andExpect(status().isUnauthorized());
  }

  @Test
  void savesAProduct() throws Exception {
    when(inventory.save("SKU-1", "Mouse", 8, 10, 50, "api")).thenReturn(MOUSE);
    mvc.perform(put("/inventory/SKU-1").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\": \" Mouse \", \"stock\": 8, \"reorderLevel\": 10, \"reorderQuantity\": 50}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Mouse"));
  }

  @Test
  void changingTheStockOfARecalledProductReturns409() throws Exception {
    when(inventory.save("SKU-1", "Mouse", 8, 10, 50, "api"))
        .thenThrow(new com.example.orders.inventory.ProductRecalledException("SKU-1"));
    mvc.perform(put("/inventory/SKU-1").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\": \"Mouse\", \"stock\": 8, \"reorderLevel\": 10, \"reorderQuantity\": 50}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.title").value("Product recalled"));
  }

  @Test
  void invalidProductReturns400() throws Exception {
    mvc.perform(put("/inventory/SKU-1").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\": \"\", \"stock\": -1, \"reorderLevel\": 0, \"reorderQuantity\": 0}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.name").exists())
        .andExpect(jsonPath("$.errors.stock").exists());
    mvc.perform(put("/inventory/bad sku!").with(auth()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\": \"x\", \"stock\": 1, \"reorderLevel\": 0, \"reorderQuantity\": 0}"))
        .andExpect(status().isBadRequest());
    verify(inventory, never()).save(anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void manualRestockPublishesTheMessage() throws Exception {
    when(restock.requestRestock("SKU-1", "manual")).thenReturn(77L);
    mvc.perform(post("/inventory/SKU-1/restock").with(auth()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.messageKey").value(77));
    verify(inventory).requestRestock("SKU-1");
  }

  @Test
  void restockOfUnknownOrDiscontinuedProductIsRefused() throws Exception {
    doThrow(new ProductNotFoundException("NOPE")).when(inventory).requestRestock("NOPE");
    doThrow(new NotReorderableException("OOS-1")).when(inventory).requestRestock("OOS-1");

    mvc.perform(post("/inventory/NOPE/restock").with(auth())).andExpect(status().isNotFound());
    mvc.perform(post("/inventory/OOS-1/restock").with(auth())).andExpect(status().isConflict());
    verify(restock, never()).requestRestock(any(), any());
  }

  @Test
  void failedPublishClearsTheRestockFlag() throws Exception {
    when(restock.requestRestock("SKU-1", "manual")).thenThrow(
        new io.camunda.client.api.command.ClientException("Camunda is down"));
    mvc.perform(post("/inventory/SKU-1/restock").with(auth())).andExpect(status().isBadGateway());
    verify(inventory).clearRestockRequest("SKU-1");
  }

  private static RequestPostProcessor auth() {
    return httpBasic("api", "api-secret");
  }
}
