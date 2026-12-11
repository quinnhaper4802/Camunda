package com.example.orders.tracking;

import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The customer's tracking page: a link that opens without a login, signed so that only who got the link
 * can see the order. It shows what the customer may see: no e-mail address, no street.
 */
@Service
public class OrderTracking {

  /** Where the order is, as the customer sees it: 0 received, 1 paid, 2 shipped, 3 delivered. */
  static final Map<OrderStatus, Integer> STAGE = Map.of(OrderStatus.RECEIVED, 0, OrderStatus.PAID, 1,
      OrderStatus.SHIPPED, 2, OrderStatus.DELAYED, 2, OrderStatus.COMPLETED, 3);
  static final Map<OrderStatus, String> LABEL = Map.of(
      OrderStatus.RECEIVED, "We received your order", OrderStatus.PAID, "Paid, being packed",
      OrderStatus.SHIPPED, "On its way", OrderStatus.DELAYED, "On its way, but delayed",
      OrderStatus.COMPLETED, "Delivered", OrderStatus.CANCELLED_NO_STOCK, "Cancelled: out of stock",
      OrderStatus.REJECTED, "Not accepted", OrderStatus.PAYMENT_FAILED, "Payment declined",
      OrderStatus.CANCELLED, "Cancelled");

  /** {@code stage}: null when the order ended without being delivered. */
  public record Tracking(String orderId, String status, String label, Integer stage, boolean ended, Instant placedAt,
      Instant updatedAt, Instant deliveredAt, BigDecimal total, String carrier, String carrierService,
      String trackingNumber, Integer deliveryDays, boolean express, String country, boolean waitingForStock,
      Instant waitingUntil, List<Update> updates) {}

  /** A message the customer got about the order. */
  public record Update(Instant at, String text) {}

  public record Link(String orderId, String token, String path) {}

  private final OrderService orders;
  private final Outbox outbox;
  private final byte[] key;

  public OrderTracking(OrderService orders, Outbox outbox, @Value("${app.tracking.secret:}") String secret,
      @Value("${app.security.password:api-secret}") String apiPassword) {
    this.orders = orders;
    this.outbox = outbox;
    // Without a secret of its own the links are signed with one derived from the API password:
    // they keep working after a restart, and change when the password does
    this.key = (secret.isBlank() ? "tracking:" + apiPassword : secret).getBytes(StandardCharsets.UTF_8);
  }

  /** The signature of an order id: 16 characters, URL safe. */
  public String token(String orderId) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      byte[] sig = mac.doFinal(orderId.getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(sig, 12));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  public boolean valid(String orderId, String token) {
    return token != null && orderId != null
        && MessageDigest.isEqual(token(orderId).getBytes(StandardCharsets.US_ASCII), token.getBytes(StandardCharsets.US_ASCII));
  }

  /** For the staff: the link to give the customer (the order must exist). */
  public Link link(String orderId) {
    orders.get(orderId);
    String token = token(orderId);
    return new Link(orderId, token, "/track.html?order=" + orderId + "&t=" + token);
  }

  /** For the customer: a wrong token and an unknown order look the same (404), so ids can't be probed. */
  public Tracking track(String orderId, String token) {
    if (!valid(orderId, token)) {
      throw notFound();
    }
    OrderEntity o;
    try {
      o = orders.get(orderId);
    } catch (OrderNotFoundException e) {
      throw notFound();
    }
    List<Update> updates = outbox.of("ORDER", orderId).stream().map(m -> new Update(m.sentAt(), m.text())).toList();
    return new Tracking(o.getOrderId(), o.getStatus().name(), LABEL.getOrDefault(o.getStatus(), o.getStatus().name()),
        STAGE.get(o.getStatus()), o.getStatus().isFinal(), o.getCreatedAt(), o.getUpdatedAt(), o.getCompletedAt(),
        o.getAmountToPay(), o.getCarrier(), o.getCarrierService(), o.getTrackingNumber(), o.getDeliveryDays(),
        o.isExpressShipping(), o.getShippingCountry(), o.isWaitingForStock(), o.getBackorderUntil(), updates);
  }

  private static ResponseStatusException notFound() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "This tracking link is not valid.");
  }
}
