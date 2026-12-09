package com.example.orders.api;

import com.example.orders.model.OrderItem;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.ShippingDecision;
import com.example.orders.process.ShippingDecision.Explanation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shipping carrier and cost (decision requirements graph shipping-carrier).
 *
 * <ul>
 *   <li>POST /shipping/quote: evaluate the decisions for a country, express or not, and items</li>
 *   <li>GET /orders/{id}/shipping-decision: what "Choose carrier" decided for an order, and why</li>
 * </ul>
 */
@Validated
@RestController
public class ShippingController {

  /** Body of POST /shipping/quote. */
  public record QuoteRequest(
      @Pattern(regexp = "[A-Za-z]{2}", message = "two-letter country code, e.g. DE") String shippingCountry,
      Boolean expressShipping,
      @NotEmpty @Size(max = 50) List<@Valid OrderItem> items) {}

  private final ShippingDecision decision;
  private final OrderService orders;

  public ShippingController(ShippingDecision decision, OrderService orders) {
    this.decision = decision;
    this.orders = orders;
  }

  @PostMapping("/shipping/quote")
  public Explanation quote(@Valid @RequestBody QuoteRequest request) {
    String country = request.shippingCountry() == null ? "DE" : request.shippingCountry().toUpperCase(Locale.ROOT);
    return decision.quote(country, Boolean.TRUE.equals(request.expressShipping()), request.items());
  }

  @GetMapping("/orders/{orderId}/shipping-decision")
  public Map<String, Object> forOrder(@PathVariable String orderId) {
    OrderEntity order = orders.get(orderId); // 404 if unknown
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("orderId", orderId);
    var explanation = order.getProcessInstanceKey() == null
        ? java.util.Optional.<Explanation>empty()
        : decision.forOrder(order.getProcessInstanceKey());
    body.put("decided", explanation.isPresent());
    body.put("choice", explanation.map(Explanation::choice).orElse(null));
    body.put("decisions", explanation.map(Explanation::decisions).orElse(List.of()));
    if (explanation.isEmpty()) {
      body.put("note", "The order hasn't reached shipping yet.");
    }
    return body;
  }
}
