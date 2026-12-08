package com.example.orders.suppliers;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * One supplier's quote within a request for quotes. Status:
 * REQUESTED (asked, no answer yet), ANSWERED (in time), NO_ANSWER (none when the quotes were
 * collected), LATE (answered after that: kept, not used), ACCEPTED (got the purchase order),
 * NOT_CHOSEN (answered in time, another quote won).
 */
@Entity
@Table(name = "supplier_quotes", uniqueConstraints = @UniqueConstraint(columnNames = {"rfqId", "supplier"}))
public class QuoteEntity {

  public static final String REQUESTED = "REQUESTED";
  public static final String ANSWERED = "ANSWERED";
  public static final String NO_ANSWER = "NO_ANSWER";
  public static final String LATE = "LATE";
  public static final String ACCEPTED = "ACCEPTED";
  public static final String NOT_CHOSEN = "NOT_CHOSEN";

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 32)
  private String rfqId;

  @Column(nullable = false, length = 16)
  private String supplier;

  @Column(nullable = false, length = 16)
  private String status;

  @Column(precision = 14, scale = 2)
  private BigDecimal unitPrice;

  private Long leadTimeSeconds;

  @Column(nullable = false)
  private Instant requestedAt;

  private Instant answeredAt;

  @Version
  private long version;

  protected QuoteEntity() {}

  QuoteEntity(String rfqId, String supplier) {
    this.rfqId = rfqId;
    this.supplier = supplier;
    this.status = REQUESTED;
  }

  @PrePersist
  void onCreate() {
    requestedAt = Instant.now();
  }

  public String getRfqId() { return rfqId; }
  public String getSupplier() { return supplier; }
  public String getStatus() { return status; }
  public BigDecimal getUnitPrice() { return unitPrice; }
  public Long getLeadTimeSeconds() { return leadTimeSeconds; }
  public Instant getRequestedAt() { return requestedAt; }
  public Instant getAnsweredAt() { return answeredAt; }

  void answer(BigDecimal unitPrice, long leadTimeSeconds, String status) {
    this.unitPrice = unitPrice;
    this.leadTimeSeconds = leadTimeSeconds;
    this.answeredAt = Instant.now();
    this.status = status;
  }

  void setStatus(String status) { this.status = status; }
}
