package com.example.orders.promotions;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One use of a promo code by an order (at most one code per order). RELEASED when the order
 * didn't go through and the compensation handler gave the use back.
 */
@Entity
@Table(name = "promo_redemptions")
public class PromoRedemptionEntity {

  public static final String REDEEMED = "REDEEMED";
  public static final String RELEASED = "RELEASED";

  @Id
  @Column(length = 64)
  private String orderId;

  @Column(nullable = false, length = 32)
  private String code;

  @Column(nullable = false, length = 16)
  private String status;

  @Column(nullable = false)
  private Instant createdAt;

  protected PromoRedemptionEntity() {}

  PromoRedemptionEntity(String orderId, String code) {
    this.orderId = orderId;
    this.code = code;
    this.status = REDEEMED;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
  }

  public String getOrderId() { return orderId; }
  public String getCode() { return code; }
  public String getStatus() { return status; }

  void setStatus(String status) { this.status = status; }
}
