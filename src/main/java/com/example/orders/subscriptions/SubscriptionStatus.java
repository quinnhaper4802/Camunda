package com.example.orders.subscriptions;

import java.util.Set;

/** Subscription statuses and customer actions (stored as text). */
public final class SubscriptionStatus {

  public static final String ACTIVE = "ACTIVE";
  public static final String PAUSED = "PAUSED";
  public static final String CANCELLED = "CANCELLED";
  public static final String COMPLETED = "COMPLETED";
  public static final String STOPPED = "STOPPED";

  public static final Set<String> FINAL = Set.of(CANCELLED, COMPLETED, STOPPED);

  public static final String SKIP = "SKIP";
  public static final String PAUSE = "PAUSE";
  public static final String RESUME = "RESUME";
  public static final String CANCEL = "CANCEL";

  /** What the process does after recording an order: the "Continue?" gateway reads it. */
  public static final String NEXT_CONTINUE = "CONTINUE";
  public static final String NEXT_DONE = "DONE";
  public static final String NEXT_STOPPED = "STOPPED";

  /** A subscription stops after this many orders in a row didn't go through. */
  public static final int MAX_CONSECUTIVE_FAILURES = 2;

  private SubscriptionStatus() {}

  /** Final status a "Notify customer" template stands for (null = none). */
  static String fromNotificationTemplate(String template) {
    return switch (template) {
      case "SUBSCRIPTION_CANCELLED" -> CANCELLED;
      case "SUBSCRIPTION_COMPLETED" -> COMPLETED;
      case "SUBSCRIPTION_STOPPED" -> STOPPED;
      default -> null;
    };
  }
}
