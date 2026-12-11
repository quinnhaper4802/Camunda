package com.example.orders.waitlist;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** A customer waiting for a product to come back in stock; one waitlist-process instance each. */
@Entity
@Table(name = "waitlist_entries", indexes = {
    @Index(name = "idx_waitlist_sku_status", columnList = "sku,status"),
    @Index(name = "idx_waitlist_created", columnList = "createdAt")})
public class WaitlistEntryEntity {

  @Id
  @Column(length = 32)
  private String waitlistId;

  @Column(nullable = false, length = 64)
  private String sku;

  @Column(nullable = false, length = 200)
  private String customerEmail;

  /** WAITING, NOTIFIED (told it is back), EXPIRED or LEFT. */
  @Column(nullable = false, length = 16)
  private String status;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant waitUntil;

  private Long processInstanceKey;

  /** When the app published ProductBackInStock for this entry, and the stock it saw then. */
  private Instant backInStockAt;

  private Integer stockWhenBack;

  private Instant endedAt;

  @Column(length = 32)
  private String lastNotification;

  protected WaitlistEntryEntity() {}

  WaitlistEntryEntity(String waitlistId, String sku, String customerEmail, Instant waitUntil) {
    this.waitlistId = waitlistId;
    this.sku = sku;
    this.customerEmail = customerEmail;
    this.status = Waitlist.WAITING;
    this.createdAt = Instant.now();
    this.waitUntil = waitUntil;
  }

  void started(long key) { this.processInstanceKey = key; }

  void backInStock(int stock) {
    this.backInStockAt = Instant.now();
    this.stockWhenBack = stock;
  }

  void notified(String template, String endStatus) {
    this.lastNotification = template;
    if (endStatus != null && Waitlist.WAITING.equals(status)) {
      this.status = endStatus;
      this.endedAt = Instant.now();
    }
  }

  public String getWaitlistId() { return waitlistId; }
  public String getSku() { return sku; }
  public String getCustomerEmail() { return customerEmail; }
  public String getStatus() { return status; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getWaitUntil() { return waitUntil; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public Instant getBackInStockAt() { return backInStockAt; }
  public Integer getStockWhenBack() { return stockWhenBack; }
  public Instant getEndedAt() { return endedAt; }
  public String getLastNotification() { return lastNotification; }
}
