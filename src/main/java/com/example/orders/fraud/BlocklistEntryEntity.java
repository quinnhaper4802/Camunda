package com.example.orders.fraud;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** An e-mail address or domain that the fraud check blocks or flags. */
@Entity
@Table(name = "fraud_blocklist", indexes = @Index(name = "idx_fraud_blocklist_value", columnList = "value_text", unique = true))
public class BlocklistEntryEntity {

  @Id
  @Column(length = 32)
  private String entryId;

  /** "sam@example.com" or "example.com", lower case. */
  @Column(name = "value_text", nullable = false, length = 200)
  private String value;

  /** BLOCK or FLAG. */
  @Column(nullable = false, length = 8)
  private String action;

  @Column(nullable = false, length = 200)
  private String reason;

  @Column(nullable = false, length = 64)
  private String addedBy;

  @Column(nullable = false)
  private Instant createdAt;

  /** Null: until somebody removes it. */
  private Instant expiresAt;

  /** How many orders it caught, and the last one (a retried job must not count the same order twice). */
  @Column(nullable = false)
  private long hits;

  @Column(length = 64)
  private String lastOrderId;

  private Instant lastHitAt;

  protected BlocklistEntryEntity() {}

  BlocklistEntryEntity(String entryId, String value, String action, String reason, String addedBy, Instant expiresAt) {
    this.entryId = entryId;
    this.value = value;
    this.action = action;
    this.reason = reason;
    this.addedBy = addedBy;
    this.createdAt = Instant.now();
    this.expiresAt = expiresAt;
  }

  void hit(String orderId) {
    if (!orderId.equals(lastOrderId)) {
      hits++;
      lastOrderId = orderId;
      lastHitAt = Instant.now();
    }
  }

  public String getEntryId() { return entryId; }
  public String getValue() { return value; }
  public String getAction() { return action; }
  public String getReason() { return reason; }
  public String getAddedBy() { return addedBy; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getExpiresAt() { return expiresAt; }
  public long getHits() { return hits; }
  public String getLastOrderId() { return lastOrderId; }
  public Instant getLastHitAt() { return lastHitAt; }
}
