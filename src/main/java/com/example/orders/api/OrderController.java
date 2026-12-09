package com.example.orders.api;

import com.example.orders.inventory.InventoryService;
import com.example.orders.model.ApprovalRequest;
import com.example.orders.model.OrderRequest;
import com.example.orders.order.OrderConflictException;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.OrderProcessService;
import com.example.orders.process.ProcessStatus;
import com.example.orders.promotions.InvalidPromoCodeException;
import com.example.orders.promotions.PromotionService;
import com.example.orders.recall.RecalledProductException;
import com.example.orders.returns.ReturnService;
import com.example.orders.returns.ReturnView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API for orders (HTTP Basic auth, see SecurityConfig).
 *
 * <ul>
 *   <li>POST /orders: place an order (starts order-process)</li>
 *   <li>GET /orders: latest orders from the database</li>
 *   <li>GET /orders/stats: counts per status and revenue over all orders</li>
 *   <li>GET /orders/{id}: order record, stock reservations, returns and live process status from Camunda</li>
 *   <li>POST /orders/{id}/delivery-confirmed: the warehouse confirms delivery (message)</li>
 *   <li>POST /orders/{id}/cancel: the customer cancels (message → event subprocess + refund)</li>
   *   <li>POST /orders/{id}/approval: the approver decides (completes the user task)</li>
 *   <li>(orders containing a recalled product are refused with 400)</li>
 * </ul>
 */
@Validated
@RestController
@RequestMapping("/orders")
public class OrderController {

  private final OrderService orders;
  private final OrderProcessService process;
  private final InventoryService inventory;
  private final ReturnService returns;
  private final PromotionService promotions;
  private final com.example.orders.giftcards.GiftCardService giftCards;

  public OrderController(OrderService orders, OrderProcessService process, InventoryService inventory,
      ReturnService returns, PromotionService promotions,
      com.example.orders.giftcards.GiftCardService giftCards) {
    this.orders = orders;
    this.process = process;
    this.inventory = inventory;
    this.returns = returns;
    this.promotions = promotions;
    this.giftCards = giftCards;
  }

  @PostMapping
  public ResponseEntity<OrderView> placeOrder(@Valid @RequestBody OrderRequest request) {
    String orderId = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    String tier = request.customerTier() == null ? "STANDARD" : request.customerTier();

    // Recalled products can't be ordered (the process would also refuse to reserve them)
    List<String> recalled = inventory.recalledAmong(
        request.items().stream().map(com.example.orders.model.OrderItem::sku).toList());
    if (recalled != null && !recalled.isEmpty()) {
      throw new RecalledProductException(recalled);
    }

    // Tell the customer now if the code can't be used (the process checks it again when pricing)
    var code = promotions.check(request.promoCode(), java.math.BigDecimal.valueOf(request.amount()));
    if (code != null && !code.valid()) {
      throw new InvalidPromoCodeException(code.reason());
    }
    giftCards.check(request.giftCardCode()); // 400 on "giftCardCode" if unknown or empty

    // Save first, so GET /orders/{id} works immediately; the process then fills in the rest
    orders.register(orderId, null, "api", request.customerEmail(), tier, request.amount());
    long processInstanceKey = process.start(orderId, request);
    OrderEntity order = orders.register(orderId, processInstanceKey, "api",
        request.customerEmail(), tier, request.amount());
    order = orders.recordShippingRequest(orderId, OrderProcessService.shippingCountry(request),
        Boolean.TRUE.equals(request.expressShipping()));

    return ResponseEntity.created(URI.create("/orders/" + orderId)).body(OrderView.of(order));
  }

  @GetMapping
  public List<OrderView> latestOrders(
      @RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit) {
    return orders.latest(limit).stream().map(OrderView::of).toList();
  }

  @GetMapping("/stats")
  public com.example.orders.order.OrderStats stats() {
    return orders.stats();
  }

  @GetMapping("/{orderId}")
  public Map<String, Object> getOrder(@PathVariable String orderId) {
    OrderEntity order = orders.get(orderId);
    ProcessStatus status = process.status(order.getProcessInstanceKey());
    Map<String, Object> body = new HashMap<>();
    body.put("order", OrderView.of(order));
    body.put("process", status);
    body.put("reservations", inventory.reservations(orderId));
    body.put("returns", returns.forOrder(orderId).stream().map(ReturnView::of).toList());
    body.put("returnWindowEndsAt", returns.windowEnd(order)); // null unless delivered
    return body;
  }

  @PostMapping("/{orderId}/delivery-confirmed")
  public ResponseEntity<Map<String, Object>> confirmDelivery(@PathVariable String orderId) {
    requireRunning(orderId, "confirm delivery for");
    long messageKey = process.confirmDelivery(orderId);
    return ResponseEntity.accepted().body(Map.of("orderId", orderId, "messageKey", messageKey));
  }

  /** Body of POST /orders/{orderId}/address. */
  public record AddressRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 300) String address) {}

  /**
   * Changes the delivery address while the order runs: 202 when the change was sent to the process
   * (which applies it, or refuses it if the parcel left in the meantime), 409 if it is too late.
   */
  @PostMapping("/{orderId}/address")
  public ResponseEntity<Map<String, Object>> changeAddress(@PathVariable String orderId,
      @Valid @RequestBody AddressRequest request) {
    OrderEntity order = orders.get(orderId); // 404 if unknown
    String refusal = OrderService.addressChangeRefusal(order);
    if (refusal != null) {
      throw new OrderConflictException("Cannot change the address: " + refusal);
    }
    if (order.getProcessInstanceKey() == null) {
      throw new OrderConflictException("Cannot change the address: order " + orderId + " has not started yet");
    }
    long messageKey = process.requestAddressChange(orderId, request.address());
    return ResponseEntity.accepted().body(Map.of("orderId", orderId, "messageKey", messageKey));
  }

  @PostMapping("/{orderId}/cancel")
  public ResponseEntity<Map<String, Object>> cancel(@PathVariable String orderId) {
    requireRunning(orderId, "cancel");
    long messageKey = process.cancel(orderId);
    return ResponseEntity.accepted().body(Map.of("orderId", orderId, "messageKey", messageKey));
  }

  /** The approver's decision: completes the "Approve order" user task (same as Tasklist). */
  @PostMapping("/{orderId}/approval")
  public ResponseEntity<Map<String, Object>> decideApproval(
      @PathVariable String orderId, @Valid @RequestBody ApprovalRequest decision) {
    OrderEntity order = requireRunning(orderId, "approve");
    process.decideApproval(order.getProcessInstanceKey(), decision.approved(), decision.comment(),
        decision.approver());
    return ResponseEntity.accepted().body(Map.of("orderId", orderId, "approved", decision.approved()));
  }

  private OrderEntity requireRunning(String orderId, String action) {
    OrderEntity order = orders.get(orderId); // 404 if unknown
    if (order.getStatus().isFinal()) {
      throw new OrderConflictException(
          "Cannot " + action + " order " + orderId + ": it is already " + order.getStatus());
    }
    return order;
  }
}
