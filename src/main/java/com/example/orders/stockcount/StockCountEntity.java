package com.example.orders.stockcount;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** A stock count (stock-count process): people count shelves, the app compares and corrects. */
@Entity
@Table(name = "stock_counts")
public class StockCountEntity {

  public enum Status { COUNTING, WAITING_APPROVAL, CORRECTING, CORRECTED, MATCHED, REJECTED, EXPIRED }

  @Id
  @Column(length = 20)
  private String countId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private Status status;

  private Long processInstanceKey;

  @Column(length = 64)
  private String startedBy;

  @Column(length = 64)
  private String decidedBy;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  protected StockCountEntity() {}

  StockCountEntity(String countId, String startedBy, Instant now) {
    this.countId = countId;
    this.status = Status.COUNTING;
    this.startedBy = startedBy;
    this.createdAt = now;
    this.updatedAt = now;
  }

  void started(long key) { this.processInstanceKey = key; }
  void status(Status status, Instant now) { this.status = status; this.updatedAt = now; }
  void decidedBy(String who) { this.decidedBy = who; }

  public String getCountId() { return countId; }
  public Status getStatus() { return status; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getStartedBy() { return startedBy; }
  public String getDecidedBy() { return decidedBy; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
}
