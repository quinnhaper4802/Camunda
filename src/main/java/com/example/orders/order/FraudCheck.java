package com.example.orders.order;

/**
 * Result of one fraud check on an order: which check, whether it raised a red flag, whether it
 * blocks the order outright, and why.
 */
public record FraudCheck(String check, boolean flagged, boolean blocked, String reason) {

  /** Stored as one line "check|flagged|blocked|reason" in the order's fraudChecks column. */
  String toLine() {
    return String.join("|", check, String.valueOf(flagged), String.valueOf(blocked),
        reason.replace("|", "/").replace("\n", " "));
  }

  static FraudCheck fromLine(String line) {
    String[] p = line.split("\\|", 4);
    return new FraudCheck(p[0], Boolean.parseBoolean(p[1]), Boolean.parseBoolean(p[2]), p.length > 3 ? p[3] : "");
  }

  /** The process variable the check's job returns (emailCheck, velocityCheck, giftCardCheck). */
  public java.util.Map<String, Object> toVariable() {
    return java.util.Map.of("check", check, "flagged", flagged, "blocked", blocked, "reason", reason);
  }
}
