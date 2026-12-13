package com.example.orders.webhooks;

import com.example.orders.notifications.NotificationEntity;
import com.example.orders.webhooks.WebhookDeliveryEntity.Status;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Outgoing webhooks: the endpoints, the deliveries, and one attempt at sending (webhook-delivery runs the retries). */
@Service
public class Webhooks {

  public static final int MAX_ENDPOINTS = 20;

  public record Endpoint(String endpointId, String url, List<String> events, boolean active, String createdBy,
      Instant createdAt, Map<Status, Long> deliveries, String secret) {}

  public record Delivery(String deliveryId, String endpointId, String event, String subjectType, String subjectId,
      Status status, int attempts, Integer lastStatusCode, String lastError, Long processInstanceKey, Instant createdAt,
      Instant updatedAt, Instant deliveredAt) {}

  /**
   * What one attempt gave: {@code retryable} says whether trying again may help (no answer, 5xx, 408, 429);
   * other 4xx and redirects won't get better by waiting.
   */
  public record Attempt(boolean delivered, boolean retryable, int attempt, Integer statusCode, String error) {}

  private final WebhookEndpointRepository endpoints;
  private final WebhookDeliveryRepository deliveries;
  private final ObjectMapper json;
  private final HttpClient http;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  @Autowired
  public Webhooks(WebhookEndpointRepository endpoints, WebhookDeliveryRepository deliveries, ObjectMapper json) {
    this(endpoints, deliveries, json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC());
  }

  Webhooks(WebhookEndpointRepository endpoints, WebhookDeliveryRepository deliveries, ObjectMapper json, HttpClient http,
      Clock clock) {
    this.endpoints = endpoints;
    this.deliveries = deliveries;
    this.json = json;
    this.http = http;
    this.clock = clock;
  }

  /** 400 for anything but an absolute http(s) URL; the answer is the only time the secret is shown. */
  @Transactional
  public Endpoint add(String url, List<String> events, String by) {
    URI uri;
    try {
      uri = URI.create(url == null ? "" : url.strip());
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url is not a URL");
    }
    if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "url must start with http:// or https:// and name a host");
    }
    if (endpoints.findByActiveTrueOrderByCreatedAtAsc().size() >= MAX_ENDPOINTS) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "At most " + MAX_ENDPOINTS + " webhooks");
    }
    List<String> wanted = events == null || events.isEmpty() ? List.of("*")
        : events.stream().map(e -> e.strip().toUpperCase()).filter(e -> e.matches("\\*|[A-Z_]{1,40}")).distinct().toList();
    if (wanted.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "events: message templates like ORDER_COMPLETED, or *");
    }
    byte[] key = new byte[24];
    random.nextBytes(key);
    WebhookEndpointEntity e = endpoints.save(new WebhookEndpointEntity("WH-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
        uri.toString(), wanted.contains("*") ? "*" : String.join(",", wanted), HexFormat.of().formatHex(key), by, clock.instant()));
    return endpoint(e, Map.of(), true);
  }

  /** Stops sending to it; deliveries under way still finish their attempts. */
  @Transactional
  public void stop(String endpointId) {
    endpoints.findById(endpointId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No webhook " + endpointId)).stop();
  }

  @Transactional(readOnly = true)
  public List<Endpoint> endpoints() {
    Map<String, Map<Status, Long>> counts = new HashMap<>();
    for (Object[] r : deliveries.countByEndpointAndStatus()) {
      counts.computeIfAbsent((String) r[0], k -> new LinkedHashMap<>()).put((Status) r[1], (Long) r[2]);
    }
    return endpoints.findAllByOrderByCreatedAtDesc().stream().map(e -> endpoint(e, counts.getOrDefault(e.getEndpointId(), Map.of()), false)).toList();
  }

  @Transactional(readOnly = true)
  public List<Delivery> deliveries(String endpointId, int limit) {
    var page = PageRequest.of(0, limit);
    return (endpointId == null || endpointId.isBlank() ? deliveries.findAllByOrderByCreatedAtDesc(page)
        : deliveries.findByEndpointIdOrderByCreatedAtDesc(endpointId, page)).stream().map(Webhooks::delivery).toList();
  }

  @Transactional(readOnly = true)
  public Delivery delivery(String deliveryId) {
    return delivery(entity(deliveryId));
  }

  @Transactional(readOnly = true)
  public List<WebhookEndpointEntity> active() {
    return endpoints.findByActiveTrueOrderByCreatedAtAsc();
  }

  /** The delivery of this message to this endpoint, unless there is one already (null then). */
  @Transactional
  public String queue(WebhookEndpointEntity endpoint, NotificationEntity n) {
    if (deliveries.existsByEndpointIdAndNotificationId(endpoint.getEndpointId(), n.getNotificationId())) {
      return null;
    }
    String id = "DLV-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("deliveryId", id);
    body.put("event", n.getTemplate());
    body.put("subjectType", n.getSubjectType());
    body.put("subjectId", n.getSubjectId());
    body.put("text", n.getText());
    body.put("at", n.getSentAt().toString());
    try {
      deliveries.save(new WebhookDeliveryEntity(id, endpoint.getEndpointId(), n.getNotificationId(), n.getTemplate(),
          n.getSubjectType(), n.getSubjectId(), json.writeValueAsString(body), clock.instant()));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
    return id;
  }

  @Transactional
  public void started(String deliveryId, long key) {
    entity(deliveryId).started(key);
  }

  @Transactional
  public void notStarted(String deliveryId) {
    deliveries.deleteById(deliveryId);
  }

  @Transactional
  public void moveCursor(String endpointId, Instant to) {
    endpoints.findById(endpointId).ifPresent(e -> e.cursor(to));
  }

  /**
   * POSTs the payload once and records how it went. A delivered one isn't sent again (a job that came twice).
   * No transaction around it: the database isn't held while the receiver takes its time.
   */
  public Attempt attempt(String deliveryId) {
    WebhookDeliveryEntity d = entity(deliveryId);
    if (d.getStatus() == Status.DELIVERED) {
      return new Attempt(true, false, d.getAttempts(), d.getLastStatusCode(), null);
    }
    WebhookEndpointEntity endpoint = endpoints.findById(d.getEndpointId()).orElseThrow();
    int attempt = d.getAttempts() + 1;
    Integer code = null;
    String error = null;
    try {
      HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint.getUrl())).timeout(Duration.ofSeconds(5))
          .header("Content-Type", "application/json")
          .header("User-Agent", "camunda8-order-demo-webhooks")
          .header("X-Webhook-Event", d.getEvent())
          .header("X-Webhook-Delivery", d.getDeliveryId())
          .header("X-Webhook-Attempt", String.valueOf(attempt))
          .header("X-Webhook-Signature", "sha256=" + sign(endpoint.getSecret(), d.getPayload()))
          .POST(HttpRequest.BodyPublishers.ofString(d.getPayload(), StandardCharsets.UTF_8)).build();
      code = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      error = "interrupted";
    } catch (Exception e) {
      error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
    }
    boolean delivered = code != null && code >= 200 && code < 300;
    if (!delivered && error == null) {
      error = "answered " + code;
    }
    d.attempted(code, delivered ? null : error, delivered, clock.instant());
    deliveries.save(d);
    return new Attempt(delivered, !delivered && retryable(code), attempt, code, delivered ? null : error);
  }

  @Transactional
  public void giveUp(String deliveryId) {
    entity(deliveryId).gaveUp(clock.instant());
  }

  static boolean retryable(Integer code) {
    return code == null || code >= 500 || code == 408 || code == 429;
  }

  /** Hex HMAC-SHA256 of the body with the endpoint's secret: the receiver computes the same to trust it. */
  public static String sign(String secret, String body) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private WebhookDeliveryEntity entity(String deliveryId) {
    return deliveries.findById(deliveryId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No delivery " + deliveryId));
  }

  private static Endpoint endpoint(WebhookEndpointEntity e, Map<Status, Long> counts, boolean withSecret) {
    return new Endpoint(e.getEndpointId(), e.getUrl(), new ArrayList<>(List.of(e.getEvents().split(","))), e.isActive(),
        e.getCreatedBy(), e.getCreatedAt(), counts, withSecret ? e.getSecret() : null);
  }

  private static Delivery delivery(WebhookDeliveryEntity d) {
    return new Delivery(d.getDeliveryId(), d.getEndpointId(), d.getEvent(), d.getSubjectType(), d.getSubjectId(), d.getStatus(),
        d.getAttempts(), d.getLastStatusCode(), d.getLastError(), d.getProcessInstanceKey(), d.getCreatedAt(), d.getUpdatedAt(),
        d.getDeliveredAt());
  }
}
