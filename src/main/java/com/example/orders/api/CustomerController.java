package com.example.orders.api;

import com.example.orders.customers.CustomerService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /customers: who ordered; GET /customers/one?email=: everything about one of them. */
@Validated
@RestController
public class CustomerController {

  private final CustomerService customers;

  public CustomerController(CustomerService customers) {
    this.customers = customers;
  }

  @GetMapping("/customers")
  public List<CustomerService.Summary> search(@RequestParam(defaultValue = "") @Size(max = 100) String q,
      @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
    return customers.search(q, limit);
  }

  @GetMapping("/customers/one")
  public CustomerService.Customer get(@RequestParam @NotBlank @Size(max = 255) String email) {
    return customers.get(email);
  }
}
