package com.example.orders.alerts;

/** What the app watches. An alert is raised while the value is above the limit somebody set. */
public enum AlertRule {
  CAMUNDA_UNREACHABLE("Camunda doesn't answer", "1 = no answer", 0),
  OPEN_INCIDENTS("Open incidents", "incidents", 10),
  APPROVALS_OVERDUE("Approvals past their due date", "tasks", 0),
  RUNNING_ORDERS("Orders in progress", "orders", 1000),
  ORDERS_FAILED("Orders that didn't complete in the last hour", "orders", 25),
  PRODUCTS_LOW("Products at or below their reorder level", "products", 5);

  private final String label;
  private final String unit;
  private final long defaultLimit;

  AlertRule(String label, String unit, long defaultLimit) {
    this.label = label;
    this.unit = unit;
    this.defaultLimit = defaultLimit;
  }

  public String label() { return label; }
  public String unit() { return unit; }
  public long defaultLimit() { return defaultLimit; }
}
