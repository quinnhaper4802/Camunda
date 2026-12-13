package com.example.orders.api;

import com.example.orders.webhooks.TestReceiver;
import com.example.orders.webhooks.Webhooks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.security.Principal;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Outgoing webhooks (webhook-delivery) and the built-in test receiver. */
@RestController
@Validated
public class WebhookController {

  public record AddRequest(@NotBlank @Size(max = 500) String url, @Size(max = 30) List<@Size(max = 40) String> events) {}

  private final Webhooks webhooks;
  private final TestReceiver receiver;

  public WebhookController(Webhooks webhooks, TestReceiver receiver) {
    this.webhooks = webhooks;
    this.receiver = receiver;
  }

  @PostMapping("/webhooks")
  public ResponseEntity<Webhooks.Endpoint> add(@Valid @RequestBody AddRequest request, Principal user) {
    var e = webhooks.add(request.url(), request.events(), user == null ? null : user.getName());
    return ResponseEntity.created(URI.create("/webhooks/" + e.endpointId())).body(e);
  }

  @GetMapping("/webhooks")
  public List<Webhooks.Endpoint> endpoints() {
    return webhooks.endpoints();
  }

  @DeleteMapping("/webhooks/{endpointId}")
  public ResponseEntity<Void> stop(@PathVariable String endpointId) {
    webhooks.stop(endpointId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/webhooks/deliveries")
  public List<Webhooks.Delivery> deliveries(@RequestParam(defaultValue = "") String endpointId,
      @RequestParam(defaultValue = "30") @Min(1) @Max(200) int limit) {
    return webhooks.deliveries(endpointId, limit);
  }

  @GetMapping("/webhooks/deliveries/{deliveryId}")
  public Webhooks.Delivery delivery(@PathVariable String deliveryId) {
    return webhooks.delivery(deliveryId);
  }

  /** No login (see SecurityConfig): the app's own webhook sender calls it like any receiver would. */
  @PostMapping("/webhook-test/{name}")
  public ResponseEntity<Void> receive(@PathVariable @Pattern(regexp = "[A-Za-z0-9-]{1,40}") String name,
      @RequestParam(defaultValue = "0") @Min(0) @Max(10) int failFirst,
      @RequestHeader(name = "X-Webhook-Delivery", defaultValue = "") String deliveryId,
      @RequestHeader(name = "X-Webhook-Event", defaultValue = "") String event,
      @RequestHeader(name = "X-Webhook-Signature", required = false) String signature,
      @RequestBody(required = false) @Size(max = 8000) String body) {
    return ResponseEntity.status(receiver.receive(name, deliveryId, event, signature, failFirst, body)).build();
  }

  @GetMapping("/webhook-test/{name}")
  public List<TestReceiver.Call> received(@PathVariable @Pattern(regexp = "[A-Za-z0-9-]{1,40}") String name) {
    return receiver.calls(name);
  }
}
