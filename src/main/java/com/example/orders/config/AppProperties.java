package com.example.orders.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Settings under "app." in application.yaml (overridable with environment variables). */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(Security security, Ai ai, Ui ui, Inventory inventory, Returns returns,
    Backorders backorders, Quotes quotes, Approval approval, Fraud fraud) {

  /** Credentials for this app's own REST API. */
  public record Security(@NotBlank String username, @NotBlank String password) {}

  /** Anthropic model used by the "AI risk review" step. */
  public record Ai(@NotBlank String model) {}

  /** How long the simulated supplier takes to deliver a restock (restock-process timer). */
  public record Inventory(@NotNull Duration supplierLeadTime) {}

  /**
   * Returns: how long after delivery a return can be requested, and how long the customer then
   * has to send the item back (the return-process deadline timer).
   */
  public record Returns(@NotNull Duration window, @NotNull Duration shippingDeadline) {}

  /**
   * Back-orders: how long an order waits for out-of-stock items to be restocked before it is
   * cancelled (counted from the first time it had to wait).
   */
  public record Backorders(@NotNull Duration maxWait) {}

  /**
   * Supplier quotes in restock-process: how long to wait for quotes, how many are enough to stop
   * waiting (1 to 3), and whether the simulated suppliers answer by themselves.
   */
  public record Quotes(@NotNull Duration deadline, @Min(1) @Max(3) int enough, boolean simulateSuppliers) {}

  /**
   * Manual approval: the approvers are reminded this often (up to 3 times), and the task is
   * handed over to the managers if nobody decided after escalateAfter (also the task's due date).
   * From fourEyesFrom (EUR), two different people must approve.
   */
  public record Approval(@NotNull Duration remindEvery, @NotNull Duration escalateAfter,
      @NotNull java.math.BigDecimal fourEyesFrom) {}

  /**
   * Fraud checks: e-mail domains that are refused outright, and how many other orders from the
   * same address within the window count as suspicious velocity.
   */
  public record Fraud(java.util.List<String> blockedDomains, @Min(1) int velocityLimit,
      @NotNull Duration velocityWindow) {}

  /** Links shown in the web dashboard (they differ between Camunda 8 Run and Docker Compose). */
  public record Ui(@NotBlank String operateUrl, @NotBlank String tasklistUrl, @NotBlank String webhookUrl) {}
}
