package com.example.orders.stockreport;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;

/** One run of the stock-report process: when, why, and what it found. */
@Entity
@Table(name = "stock_reports")
public class StockReportEntity {

  @Id
  @Column(length = 32)
  private String reportId;

  /** "schedule" (timer start event) or "request" (message start event). */
  @Column(name = "run_trigger", nullable = false, length = 16)
  private String trigger;

  /** Who pressed "Run report now" (null for the schedule). */
  @Column(length = 60)
  private String requestedBy;

  private Long processInstanceKey;

  @Column(nullable = false)
  private int products;

  @Column(nullable = false)
  private int findings;

  /** One finding per line: "KIND|SKU|text" (see {@link StockReportService.Finding}). */
  @Lob
  @Column(columnDefinition = "CLOB")
  private String lines;

  @Column(nullable = false)
  private Instant createdAt;

  /** Set by "Send report to purchasing" (null if there was nothing to report). */
  private Instant notifiedAt;

  protected StockReportEntity() {}

  StockReportEntity(String reportId, String trigger, String requestedBy, Long processInstanceKey,
      int products, int findings, String lines) {
    this.reportId = reportId;
    this.trigger = trigger;
    this.requestedBy = requestedBy;
    this.processInstanceKey = processInstanceKey;
    this.products = products;
    this.findings = findings;
    this.lines = lines;
  }

  @PrePersist
  void created() {
    if (createdAt == null) {
      createdAt = Instant.now();
    }
  }

  public String getReportId() { return reportId; }
  public String getTrigger() { return trigger; }
  public String getRequestedBy() { return requestedBy; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public int getProducts() { return products; }
  public int getFindings() { return findings; }
  public String getLines() { return lines == null ? "" : lines; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getNotifiedAt() { return notifiedAt; }

  void markNotified() {
    if (notifiedAt == null) {
      notifiedAt = Instant.now();
    }
  }
}
