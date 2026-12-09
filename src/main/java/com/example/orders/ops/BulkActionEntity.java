package com.example.orders.ops;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/** One Camunda batch operation this app started, with the instances (and their orders) it covers. */
@Entity
@Table(name = "bulk_actions")
public class BulkActionEntity {

  @Id
  @Column(length = 32)
  private String batchOperationKey;

  @Column(nullable = false, length = 32)
  private String action;

  @Column(nullable = false, length = 200)
  private String label;

  /** "instanceKey=orderId=processId" entries separated by ";". */
  @Column(nullable = false, length = 8000)
  private String targets;

  @Column(nullable = false, length = 64)
  private String operator;

  @Column(nullable = false)
  private Instant createdAt;

  protected BulkActionEntity() {}

  BulkActionEntity(String batchOperationKey, String action, String label, List<Target> targets, String operator) {
    this.batchOperationKey = batchOperationKey;
    this.action = action;
    this.label = label;
    this.targets = String.join(";", targets.stream()
        .map(t -> t.processInstanceKey() + "=" + t.orderId() + "=" + t.processId()).toList());
    this.operator = operator;
    this.createdAt = Instant.now();
  }

  public record Target(long processInstanceKey, String orderId, String processId) {}

  public String getBatchOperationKey() { return batchOperationKey; }
  public String getAction() { return action; }
  public String getLabel() { return label; }
  public String getOperator() { return operator; }
  public Instant getCreatedAt() { return createdAt; }

  public List<Target> getTargets() {
    return Arrays.stream(targets.split(";")).filter(s -> !s.isBlank()).map(s -> {
      String[] p = s.split("=", 3);
      return new Target(Long.parseLong(p[0]), p[1], p.length > 2 ? p[2] : null);
    }).toList();
  }
}
