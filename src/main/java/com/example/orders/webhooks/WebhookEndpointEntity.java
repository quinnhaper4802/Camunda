package com.example.orders.webhooks;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** A URL that gets the app's events (customer messages) as signed JSON POSTs. */
@Entity
@Table(name = "webhook_endpoints")
public class WebhookEndpointEntity {

  @Id
  @Column(length = 16)
  private String endpointId;

  @Column(nullable = false, length = 500)
  private String url;

  /** Comma-separated message templates, e.g. ORDER_COMPLETED,ORDER_CANCELLED; "*" for all. */
  @Column(nullable = false, length = 500)
  private String events;

  /** Key of the X-Webhook-Signature HMAC; shown once, when the endpoint is added. */
  @Column(nullable = false, length = 64)
  private String secret;

  @Column(nullable = false)
  private boolean active;

  /** Messages sent at or after this moment are still to be looked at. */
  @Column(nullable = false)
  private Instant cursorAt;

  @Column(length = 64)
  private String createdBy;

  @Column(nullable = false)
  private Instant createdAt;

  protected WebhookEndpointEntity() {}

  WebhookEndpointEntity(String endpointId, String url, String events, String secret, String createdBy, Instant now) {
    this.endpointId = endpointId;
    this.url = url;
    this.events = events;
    this.secret = secret;
    this.active = true;
    this.cursorAt = now;
    this.createdBy = createdBy;
    this.createdAt = now;
  }

  void cursor(Instant at) { this.cursorAt = at; }
  void stop() { this.active = false; }

  public String getEndpointId() { return endpointId; }
  public String getUrl() { return url; }
  public String getEvents() { return events; }
  public String getSecret() { return secret; }
  public boolean isActive() { return active; }
  public Instant getCursorAt() { return cursorAt; }
  public String getCreatedBy() { return createdBy; }
  public Instant getCreatedAt() { return createdAt; }

  public boolean wants(String template) {
    if ("*".equals(events)) return true;
    for (String e : events.split(",")) {
      if (e.strip().equalsIgnoreCase(template)) return true;
    }
    return false;
  }
}
