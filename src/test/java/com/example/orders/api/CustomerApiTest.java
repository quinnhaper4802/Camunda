package com.example.orders.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orders.config.AppProperties;
import com.example.orders.config.SecurityConfig;
import com.example.orders.customers.CustomerService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(CustomerController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
class CustomerApiTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private CustomerService customers;
  @MockitoBean private com.example.orders.customers.CustomerSegments segments;

  private void expect(String path, int code) throws Exception {
    mvc.perform(get(path).with(httpBasic("api", "api-secret"))).andExpect(status().is(code));
  }

  @Test
  void searchesAndShowsOneCustomer() throws Exception {
    when(customers.get("no@example.com")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "No customer"));
    expect("/customers", 200);
    verify(customers).search("", 25);
    expect("/customers?q=ana&limit=5", 200);
    verify(customers).search("ana", 5);
    expect("/customers?limit=101", 400);
    expect("/customers/one?email=ana@example.com", 200);
    expect("/customers/one?email=no@example.com", 404);
    expect("/customers/one?email=", 400);
    expect("/customers/one", 400);
    mvc.perform(get("/customers")).andExpect(status().isUnauthorized());
  }
}
