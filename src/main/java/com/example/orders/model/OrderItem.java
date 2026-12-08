package com.example.orders.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** One line of an order. A SKU starting with "OOS-" simulates an out-of-stock item. */
public record OrderItem(@NotBlank @Size(max = 64) String sku, @Positive @Max(1000) int quantity) {}
