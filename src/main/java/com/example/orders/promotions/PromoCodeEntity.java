package com.example.orders.promotions;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** A promo code customers can enter with an order, managed in the dashboard or API. */
@Entity
@Table(name = "promo_codes")
public class PromoCodeEntity {

  /** Always stored in upper case; customers can type it in any case. */
  @Id
  @Column(length = 32)
  private String code;

  @Column(nullable = false, length = 120)
  private String description;

  /** PERCENT or FIXED (plain text, so new types need no schema change). */
  @Column(nullable = false, length = 16)
  private String type;

  @Column(name = "discount_value", nullable = false, precision = 14, scale = 2)
  private BigDecimal value;

  /** The order amount must be at least this much (0 = any order). */
  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal minOrderAmount;

  /** Null = never expires. */
  private Instant validUntil;

  /** Null = unlimited. */
  private Integer maxRedemptions;

  @Column(nullable = false)
  private int redemptions;

  @Column(nullable = false)
  private boolean active;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected PromoCodeEntity() {}

  PromoCodeEntity(String code) {
    this.code = code;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
    updatedAt = createdAt;
  }

  @PreUpdate
  void onUpdate() {
    updatedAt = Instant.now();
  }

  public String getCode() { return code; }
  public String getDescription() { return description; }
  public String getType() { return type; }
  public BigDecimal getValue() { return value; }
  public BigDecimal getMinOrderAmount() { return minOrderAmount; }
  public Instant getValidUntil() { return validUntil; }
  public Integer getMaxRedemptions() { return maxRedemptions; }
  public int getRedemptions() { return redemptions; }
  public boolean isActive() { return active; }
  public Instant getUpdatedAt() { return updatedAt; }

  void update(String description, String type, BigDecimal value, BigDecimal minOrderAmount,
      Instant validUntil, Integer maxRedemptions, boolean active) {
    this.description = description;
    this.type = type;
    this.value = value;
    this.minOrderAmount = minOrderAmount;
    this.validUntil = validUntil;
    this.maxRedemptions = maxRedemptions;
    this.active = active;
  }

  void setRedemptions(int redemptions) { this.redemptions = redemptions; }
}
