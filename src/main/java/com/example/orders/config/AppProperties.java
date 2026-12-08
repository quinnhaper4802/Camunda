package com.example.orders.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Settings under "app." in application.yaml (overridable with environment variables). */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(Security security, Ai ai) {

  /** Credentials for this app's own REST API. */
  public record Security(@NotBlank String username, @NotBlank String password) {}

  /** Anthropic model used by the "AI risk review" step. */
  public record Ai(@NotBlank String model) {}
}
