package com.example.orders.returns;

/** Where a return stands, as stored in the database. */
public enum ReturnStatus {
  REQUESTED(false),
  /** Label sent; waiting for the parcel to arrive at the warehouse. */
  AWAITING_ITEM(false),
  /** Parcel arrived; waiting for the warehouse inspection (user task). */
  INSPECTING(false),
  REFUNDED(true),
  REJECTED(true),
  /** The customer didn't send the item back before the deadline. */
  EXPIRED(true);

  private final boolean finalStatus;

  ReturnStatus(boolean finalStatus) {
    this.finalStatus = finalStatus;
  }

  public boolean isFinal() {
    return finalStatus;
  }

  /** Maps the template of a "notify-return" task to the status it means (null = no change). */
  public static ReturnStatus fromNotificationTemplate(String template) {
    return switch (template) {
      case "RETURN_LABEL" -> AWAITING_ITEM;
      case "RETURN_REFUNDED" -> REFUNDED;
      case "RETURN_REJECTED" -> REJECTED;
      case "RETURN_EXPIRED" -> EXPIRED;
      default -> null;
    };
  }
}
