package com.example.orders.stockreport;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of the stock report (app.stock-report.*). How often it runs is in the BPMN (timer
 * start event), because a timer start event can't read anything from the app.
 *
 * @param slowAfter a product with stock that sold nothing for this long is a "slow mover"
 * @param keep how many reports to keep (older ones are deleted)
 */
@Validated
@ConfigurationProperties(prefix = "app.stock-report")
public record StockReportProperties(@NotNull Duration slowAfter, @Min(1) int keep) {}
