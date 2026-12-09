package com.example.orders.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

/** One order. The process instance owns the flow; this table is the business record. */
@Entity
@Table(name = "orders")
public class OrderEntity {

  @Id
  @Column(length = 64)
  private String orderId;

  private Long processInstanceKey;

  @Column(nullable = false, length = 16)
  private String source;

  @Column(nullable = false)
  private String customerEmail;

  @Column(nullable = false, length = 32)
  private String customerTier;

  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  @Column(precision = 14, scale = 2)
  private BigDecimal amountUsd;

  /** Pricing ("Price order" step): discount from promotions and what the customer pays. */
  @Column(precision = 14, scale = 2)
  private BigDecimal discount;

  /** Null until the order is priced; then amount - discount. */
  @Column(precision = 14, scale = 2)
  private BigDecimal total;

  /** The promo code the customer entered, and whether it applied ("APPLIED" or why not). */
  @Column(length = 32)
  private String promoCode;

  @Column(length = 200)
  private String promoCodeStatus;

  /** Labels of the promotions that applied, one per line. */
  @Column(length = 1000)
  private String promotions;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 32)
  private OrderStatus status;

  private String transactionId;
  private String refundId;
  private String trackingNumber;
  private String lastNotification;

  /** Set when a product recall stopped this order: the recalled SKU. */
  @Column(length = 64)
  private String recalledSku;

  /** The gift card the order paid with, and how much it paid (the rest was charged to the card). */
  @Column(length = 32)
  private String giftCardCode;

  @Column(precision = 14, scale = 2)
  private BigDecimal giftCardAmount;

  /**
   * Back-order: the SKUs the order is waiting for, as ",SKU-1,SKU-2," (null when it is not
   * waiting), and the deadline after which it gives up (set the first time it waits).
   */
  @Column(length = 512)
  private String backorderSkus;

  private Instant backorderUntil;

  /**
   * Manual approval: when it is due, which group may decide ("approvers", later "managers"),
   * how many reminders were sent, and when it was handed over. All null if no approval was needed.
   */
  private Instant approvalDueAt;

  /** Results of the fraud checks that ran, one FraudCheck line each (null if none ran). */
  @Column(length = 1000)
  private String fraudChecks;

  @Column(length = 40)
  private String approvalGroup;

  private Integer approvalReminders;

  /** Approval rounds needed (2 = four-eyes rule) and who decided each, as "1:name" lines. */
  private Integer approvalsNeeded;

  @Column(length = 400)
  private String approvalDecidedBy;

  private Instant approvalEscalatedAt;

  /** Where the parcel goes. The customer can change it until "Ship order" hands it to the carrier. */
  @Column(length = 300)
  private String shippingAddress;

  /** Where to and how fast: the inputs of the "Choose carrier" decision (null: Germany, standard). */
  @Column(length = 2)
  private String shippingCountry;

  private Boolean expressShipping;

  /** What the "Choose carrier" decision picked; recorded by "Ship order". */
  @Column(length = 40)
  private String carrier;

  @Column(length = 60)
  private String carrierService;

  @Column(precision = 12, scale = 2)
  private BigDecimal shippingCost;

  private Integer deliveryDays;

  /** The address the parcel was handed over with (set by "Ship order"). */
  @Column(length = 300)
  private String shippedTo;

  /** How many address changes were applied, and what happened to the last request. */
  private Integer addressChanges;

  @Column(length = 400)
  private String addressChangeNote;

  /** When the order was delivered (status COMPLETED); starts the return window. */
  private Instant completedAt;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  /** Optimistic locking: concurrent updates fail and the job is retried instead of losing data. */
  @Version
  private long version;

  protected OrderEntity() {}

  public OrderEntity(String orderId, String source, String customerEmail, String customerTier,
      BigDecimal amount) {
    this.orderId = orderId;
    this.source = source;
    this.customerEmail = customerEmail;
    this.customerTier = customerTier;
    this.amount = amount;
    this.status = OrderStatus.RECEIVED;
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

  public String getOrderId() { return orderId; }
  public Long getProcessInstanceKey() { return processInstanceKey; }
  public String getSource() { return source; }
  public String getCustomerEmail() { return customerEmail; }
  public String getCustomerTier() { return customerTier; }
  public BigDecimal getAmount() { return amount; }
  public BigDecimal getAmountUsd() { return amountUsd; }
  public BigDecimal getDiscount() { return discount; }
  public BigDecimal getTotal() { return total; }
  public String getPromoCode() { return promoCode; }
  public String getPromoCodeStatus() { return promoCodeStatus; }
  public String getPromotions() { return promotions; }
  /** What the customer pays: the total after discounts, or the amount if not priced yet. */
  public BigDecimal getAmountToPay() { return total != null ? total : amount; }
  public OrderStatus getStatus() { return status; }
  public String getTransactionId() { return transactionId; }
  public String getRefundId() { return refundId; }
  public String getTrackingNumber() { return trackingNumber; }
  public String getLastNotification() { return lastNotification; }
  public String getRecalledSku() { return recalledSku; }
  public String getGiftCardCode() { return giftCardCode; }
  public BigDecimal getGiftCardAmount() { return giftCardAmount; }
  public Instant getBackorderUntil() { return backorderUntil; }

  /** The SKUs the order is waiting for (empty when it is not on back-order). */
  public java.util.List<String> getBackorderSkus() {
    return backorderSkus == null ? java.util.List.of()
        : java.util.Arrays.stream(backorderSkus.split(",")).filter(s -> !s.isEmpty()).toList();
  }

  public boolean isWaitingForStock() { return backorderSkus != null; }
  public Instant getApprovalDueAt() { return approvalDueAt; }

  /** The fraud checks that ran on this order, in the order they finished. */
  public java.util.List<FraudCheck> getFraudChecks() {
    return fraudChecks == null ? java.util.List.of()
        : fraudChecks.lines().filter(l -> !l.isBlank()).map(FraudCheck::fromLine).toList();
  }
  public String getApprovalGroup() { return approvalGroup; }
  public int getApprovalReminders() { return approvalReminders == null ? 0 : approvalReminders; }
  public Instant getApprovalEscalatedAt() { return approvalEscalatedAt; }
  public int getApprovalsNeeded() { return approvalsNeeded == null ? 0 : approvalsNeeded; }

  /** Who decided each approval round so far, in round order. */
  public java.util.SortedMap<Integer, String> getApprovalDecidedBy() {
    java.util.SortedMap<Integer, String> byRound = new java.util.TreeMap<>();
    if (approvalDecidedBy != null) {
      approvalDecidedBy.lines().filter(l -> l.contains(":")).forEach(l -> {
        int colon = l.indexOf(':');
        byRound.put(Integer.parseInt(l.substring(0, colon)), l.substring(colon + 1));
      });
    }
    return byRound;
  }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }
  public Instant getCompletedAt() { return completedAt; }

  void setProcessInstanceKey(Long processInstanceKey) { this.processInstanceKey = processInstanceKey; }
  void setAmountUsd(BigDecimal amountUsd) { this.amountUsd = amountUsd; }
  void setStatus(OrderStatus status) { this.status = status; }
  void setTransactionId(String transactionId) { this.transactionId = transactionId; }
  void setRefundId(String refundId) { this.refundId = refundId; }
  void setTrackingNumber(String trackingNumber) { this.trackingNumber = trackingNumber; }
  void setLastNotification(String lastNotification) { this.lastNotification = lastNotification; }
  void setRecalledSku(String recalledSku) { this.recalledSku = recalledSku; }
  void setGiftCard(String giftCardCode, BigDecimal giftCardAmount) {
    this.giftCardCode = giftCardCode;
    this.giftCardAmount = giftCardAmount;
  }
  void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
  void setBackorder(java.util.Collection<String> skus) {
    this.backorderSkus = skus == null || skus.isEmpty() ? null : "," + String.join(",", skus) + ",";
  }
  void setBackorderUntil(Instant backorderUntil) { this.backorderUntil = backorderUntil; }
  /** Set once: a second round (four-eyes) keeps the first round's due date and group. */
  void setApproval(Instant dueAt, String group) {
    if (this.approvalDueAt == null) {
      this.approvalDueAt = dueAt;
      this.approvalGroup = group;
    }
  }
  /** Adds the result, replacing an earlier one of the same check (a retried job). */
  void putFraudCheck(FraudCheck result) {
    java.util.List<FraudCheck> all = new java.util.ArrayList<>(getFraudChecks());
    all.removeIf(c -> c.check().equals(result.check()));
    all.add(result);
    this.fraudChecks = String.join("\n", all.stream().map(FraudCheck::toLine).toList());
  }
  void setApprovalsNeeded(int rounds) { this.approvalsNeeded = rounds; }
  void putApprovalDecider(int round, String name) {
    var byRound = getApprovalDecidedBy();
    byRound.put(round, name.replace("\n", " ").replace(":", " "));
    this.approvalDecidedBy = String.join("\n",
        byRound.entrySet().stream().map(e -> e.getKey() + ":" + e.getValue()).toList());
  }
  public String getShippingAddress() { return shippingAddress; }
  public String getShippingCountry() { return shippingCountry; }
  public boolean isExpressShipping() { return Boolean.TRUE.equals(expressShipping); }
  public String getCarrier() { return carrier; }
  public String getCarrierService() { return carrierService; }
  public BigDecimal getShippingCost() { return shippingCost; }
  public Integer getDeliveryDays() { return deliveryDays; }

  void setShippingRequest(String country, boolean express) {
    this.shippingCountry = country;
    this.expressShipping = express;
  }

  void setCarrier(String carrier, String service, BigDecimal cost, Integer days) {
    this.carrier = carrier;
    this.carrierService = service;
    this.shippingCost = cost;
    this.deliveryDays = days;
  }
  public String getShippedTo() { return shippedTo; }
  public int getAddressChanges() { return addressChanges == null ? 0 : addressChanges; }
  public String getAddressChangeNote() { return addressChangeNote; }
  void setShippingAddress(String address) { this.shippingAddress = address; }
  void setShippedTo(String address) { this.shippedTo = address; }
  void addAddressChange() { this.addressChanges = getAddressChanges() + 1; }
  void setAddressChangeNote(String note) {
    this.addressChangeNote = note == null || note.length() <= 400 ? note : note.substring(0, 400);
  }
  void addApprovalReminder() { this.approvalReminders = getApprovalReminders() + 1; }
  void setApprovalEscalated(String group, Instant at) {
    this.approvalGroup = group;
    this.approvalEscalatedAt = at;
  }

  void setPricing(BigDecimal discount, BigDecimal total, String promoCode, String promoCodeStatus,
      String promotions) {
    this.discount = discount;
    this.total = total;
    this.promoCode = promoCode;
    this.promoCodeStatus = promoCodeStatus;
    this.promotions = promotions;
  }
}
