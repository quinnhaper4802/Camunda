package com.example.orders.api;

import com.example.orders.order.OrderService;
import com.example.orders.process.MessageSubscriptions;
import com.example.orders.returns.ReturnService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Message subscriptions: which instances wait for which message (and with which correlation key),
 * which messages arrived, and sending one to a waiting instance.
 */
@RestController
public class MessageController {

  private final MessageSubscriptions messages;
  private final OrderService orders;
  private final ReturnService returns;

  public MessageController(MessageSubscriptions messages, OrderService orders, ReturnService returns) {
    this.messages = messages;
    this.orders = orders;
    this.returns = returns;
  }

  public record CorrelateRequest(
      @NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{1,100}", message = "a message name") String messageName,
      @NotBlank @Size(max = 200) String correlationKey,
      Map<String, Object> variables) {}

  @GetMapping("/ops/messages")
  public MessageSubscriptions.Overview overview() {
    return messages.overview();
  }

  @GetMapping("/ops/messages/declared")
  public List<MessageSubscriptions.Use> declared() {
    return messages.uses();
  }

  @PostMapping("/ops/messages/correlate")
  public MessageSubscriptions.Correlated correlate(@Valid @RequestBody CorrelateRequest request, Principal user) {
    return messages.correlate(request.messageName(), request.correlationKey().trim(), request.variables(), user.getName());
  }

  @GetMapping("/orders/{orderId}/messages")
  public MessageSubscriptions.InstanceMessages order(@PathVariable String orderId) {
    return messages.of(orders.get(orderId).getProcessInstanceKey());
  }

  @GetMapping("/returns/{returnId}/messages")
  public MessageSubscriptions.InstanceMessages returned(@PathVariable String returnId) {
    return messages.of(returns.get(returnId).getProcessInstanceKey());
  }
}
