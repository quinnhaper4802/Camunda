package com.example.orders.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Settings under "app." in application.yaml (overridable with environment variables). */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(Security security, Ai ai, Ui ui, Inventory inventory) {

  /** Credentials for this app's own REST API. */
  public record Security(@NotBlank String username, @NotBlank String password) {}

  /** Anthropic model used by the "AI risk review" step. */
  public record Ai(@NotBlank String model) {}

  /** Links shown in the web dashboard (they differ between Camunda 8 Run and Docker Compose). */
  /** How long the simulated supplier takes to deliver a restock (restock-process timer). */
  public record Inventory(@NotNull Duration supplierLeadTime) {}

  public record Ui(@NotBlank String operateUrl, @NotBlank String tasklistUrl, @NotBlank String webhookUrl) {}
}
