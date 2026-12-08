package com.example.orders.giftcards;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** A gift card: a code with a balance in EUR that orders can pay with, fully or partly. */
@Entity
@Table(name = "gift_cards")
public class GiftCardEntity {

  @Id
  @Column(length = 32)
  private String code;

  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal initialAmount;

  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal balance;

  /** Who got the card (optional, shown in the dashboard). */
  @Column(length = 200)
  private String recipientEmail;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Version
  private long version;

  protected GiftCardEntity() {}

  GiftCardEntity(String code, BigDecimal amount, String recipientEmail) {
    this.code = code;
    this.initialAmount = amount;
    this.balance = amount;
    this.recipientEmail = recipientEmail;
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
  public BigDecimal getInitialAmount() { return initialAmount; }
  public BigDecimal getBalance() { return balance; }
  public String getRecipientEmail() { return recipientEmail; }
  public Instant getCreatedAt() { return createdAt; }

  void setBalance(BigDecimal balance) { this.balance = balance; }
}
