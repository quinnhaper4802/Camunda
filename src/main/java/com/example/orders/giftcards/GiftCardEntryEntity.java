package com.example.orders.giftcards;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * One booking on a gift card: issued, used by an order, given back when the order didn't go
 * through, or credited back by a return. An order has at most one booking of each kind, which
 * makes retried jobs harmless.
 */
@Entity
@Table(name = "gift_card_entries", uniqueConstraints = @UniqueConstraint(columnNames = {"order_id", "kind"}))
public class GiftCardEntryEntity {

  /** The card was issued (no order). */
  public static final String ISSUED = "ISSUED";
  /** An order paid with the card. */
  public static final String REDEEMED = "REDEEMED";
  /** The order didn't go through (card declined, cancelled, recalled): the compensation gave it back. */
  public static final String RESTORED = "RESTORED";
  /** A return was refunded: the part paid with the card goes back on the card. */
  public static final String RETURN_CREDIT = "RETURN_CREDIT";

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 32)
  private String code;

  @Column(name = "order_id", length = 64)
  private String orderId;

  @Column(nullable = false, length = 16)
  private String kind;

  /** Positive: added to the balance; negative: taken from it. */
  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  @Column(nullable = false)
  private Instant createdAt;

  protected GiftCardEntryEntity() {}

  GiftCardEntryEntity(String code, String orderId, String kind, BigDecimal amount) {
    this.code = code;
    this.orderId = orderId;
    this.kind = kind;
    this.amount = amount;
  }

  @PrePersist
  void onCreate() {
    createdAt = Instant.now();
  }

  public String getCode() { return code; }
  public String getOrderId() { return orderId; }
  public String getKind() { return kind; }
  public BigDecimal getAmount() { return amount; }
  public Instant getCreatedAt() { return createdAt; }
}
