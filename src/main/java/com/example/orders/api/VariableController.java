package com.example.orders.api;

import com.example.orders.order.OrderService;
import com.example.orders.process.VariableInspector;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The variables of an order's process instances, by scope, and changing one in an active scope. */
@RestController
public class VariableController {

  private final VariableInspector variables;
  private final OrderService orders;

  public VariableController(VariableInspector variables, OrderService orders) {
    this.variables = variables;
    this.orders = orders;
  }

  /** {@code value}: the new value as JSON text, e.g. {@code "\"DE\""}, {@code "42"} or {@code "{\"a\": 1}"}. */
  public record SetRequest(
      @NotNull Long scopeKey,
      @NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_]{0,99}", message = "a variable name") String name,
      @NotNull String value) {}

  @GetMapping("/orders/{orderId}/variables")
  public VariableInspector.View list(@PathVariable String orderId) {
    return variables.of(orders.get(orderId).getProcessInstanceKey());
  }

  @GetMapping("/orders/{orderId}/variables/{variableKey}")
  public Map<String, String> full(@PathVariable String orderId, @PathVariable long variableKey) {
    return Map.of("value", variables.fullValue(orders.get(orderId).getProcessInstanceKey(), variableKey));
  }

  @PutMapping("/orders/{orderId}/variables")
  public VariableInspector.VariableView set(@PathVariable String orderId, @Valid @RequestBody SetRequest request,
      Principal user) {
    return variables.set(orders.get(orderId).getProcessInstanceKey(), orderId, request.scopeKey(), request.name(),
        request.value(), user.getName());
  }
}
