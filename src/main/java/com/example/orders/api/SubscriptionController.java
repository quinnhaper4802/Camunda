package com.example.orders.api;

import com.example.orders.inventory.InventoryService;
import com.example.orders.model.OrderItem;
import com.example.orders.process.SubscriptionProcessService;
import com.example.orders.recall.RecalledProductException;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.subscriptions.SubscriptionService;
import com.example.orders.subscriptions.SubscriptionService.SubscriptionView;
import com.example.orders.subscriptions.SubscriptionStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Subscriptions (HTTP Basic auth).
 *
 * <ul>
 *   <li>POST /subscriptions: subscribe (starts subscription-process; the first order is placed right away)</li>
 *   <li>GET /subscriptions, GET /subscriptions/{id}: subscriptions with their orders</li>
 *   <li>POST /subscriptions/{id}/skip | pause | resume | cancel: the customer's requests (messages)</li>
 * </ul>
 */
@Validated
@RestController
@RequestMapping("/subscriptions")
public class SubscriptionController {

  /** Body of POST /subscriptions. */
  public record SubscriptionRequest(
      @NotBlank @Email @Size(max = 200) String customerEmail,
      @Pattern(regexp = "STANDARD|VIP", message = "must be STANDARD or VIP") String customerTier,
      @Positive @DecimalMax("1000000") double amount,
      @NotEmpty @Size(max = 20) List<@Valid OrderItem> items,
      @Size(max = 40) String paymentMethod,
      @NotBlank @Size(max = 32) String interval,
      @Min(1) @Max(1000) Integer deliveries) {}

  private final SubscriptionService subscriptions;
  private final SubscriptionProcessService process;
  private final InventoryService inventory;

  public SubscriptionController(SubscriptionService subscriptions, SubscriptionProcessService process,
      InventoryService inventory) {
    this.subscriptions = subscriptions;
    this.process = process;
    this.inventory = inventory;
  }

  @PostMapping
  public ResponseEntity<SubscriptionView> subscribe(@Valid @RequestBody SubscriptionRequest request) {
    List<String> recalled = inventory.recalledAmong(request.items().stream().map(OrderItem::sku).toList());
    if (recalled != null && !recalled.isEmpty()) {
      throw new RecalledProductException(recalled);
    }
    SubscriptionEntity s = subscriptions.create(request.customerEmail(), request.customerTier(),
        request.items(), request.amount(), request.paymentMethod(), request.interval(), request.deliveries());
    try {
      subscriptions.attachProcess(s.getSubscriptionId(), process.start(s, request.items()));
    } catch (RuntimeException e) {
      subscriptions.abort(s.getSubscriptionId());
      throw e;
    }
    return ResponseEntity.created(URI.create("/subscriptions/" + s.getSubscriptionId()))
        .body(subscriptions.subscription(s.getSubscriptionId()));
  }

  @GetMapping
  public List<SubscriptionView> all() {
    return subscriptions.subscriptions();
  }

  @GetMapping("/{subscriptionId}")
  public SubscriptionView one(@PathVariable String subscriptionId) {
    return subscriptions.subscription(subscriptionId);
  }

  @PostMapping("/{subscriptionId}/skip")
  public ResponseEntity<Map<String, Object>> skip(@PathVariable String subscriptionId) {
    return request(subscriptionId, SubscriptionStatus.SKIP);
  }

  @PostMapping("/{subscriptionId}/pause")
  public ResponseEntity<Map<String, Object>> pause(@PathVariable String subscriptionId) {
    return request(subscriptionId, SubscriptionStatus.PAUSE);
  }

  @PostMapping("/{subscriptionId}/resume")
  public ResponseEntity<Map<String, Object>> resume(@PathVariable String subscriptionId) {
    return request(subscriptionId, SubscriptionStatus.RESUME);
  }

  @PostMapping("/{subscriptionId}/cancel")
  public ResponseEntity<Map<String, Object>> cancel(@PathVariable String subscriptionId) {
    return request(subscriptionId, SubscriptionStatus.CANCEL);
  }

  /** Records the request (404/409 if it doesn't fit), then sends it to the process. */
  private ResponseEntity<Map<String, Object>> request(String subscriptionId, String action) {
    subscriptions.requestAction(subscriptionId, action);
    try {
      long messageKey = process.request(subscriptionId, action);
      return ResponseEntity.accepted().body(Map.of("subscriptionId", subscriptionId, "action", action,
          "messageKey", messageKey));
    } catch (RuntimeException e) {
      subscriptions.clearAction(subscriptionId, action);
      throw e;
    }
  }
}
