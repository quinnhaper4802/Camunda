package com.example.orders.stockcount;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/** One shelf of a stock count: what the books said when it was counted, and what was found. */
@Entity
@Table(name = "stock_count_lines", uniqueConstraints = @UniqueConstraint(columnNames = {"countId", "sku"}))
public class StockCountLineEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 20)
  private String countId;

  @Column(nullable = false, length = 64)
  private String sku;

  /** The stock in the app at the moment the shelf was counted. */
  private Integer books;

  private Integer counted;

  @Column(length = 64)
  private String countedBy;

  private Instant countedAt;

  /** The correction was applied (so a retried job doesn't apply it twice). */
  @Column(nullable = false)
  private boolean corrected;

  protected StockCountLineEntity() {}

  StockCountLineEntity(String countId, String sku) {
    this.countId = countId;
    this.sku = sku;
  }

  void counted(int books, int counted, String by, Instant at) {
    this.books = books;
    this.counted = counted;
    this.countedBy = by;
    this.countedAt = at;
  }

  void clear() {
    this.books = null;
    this.counted = null;
    this.countedBy = null;
    this.countedAt = null;
  }

  void corrected() { this.corrected = true; }

  public String getCountId() { return countId; }
  public String getSku() { return sku; }
  public Integer getBooks() { return books; }
  public Integer getCounted() { return counted; }
  public String getCountedBy() { return countedBy; }
  public Instant getCountedAt() { return countedAt; }
  public boolean isCorrected() { return corrected; }

  /** counted - books; null while not counted. */
  public Integer difference() {
    return books == null || counted == null ? null : counted - books;
  }
}
