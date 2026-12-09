package com.example.orders.model;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /orders/{id}/approval: the approver's decision, and optionally who decides
 * (required for orders under the four-eyes rule).
 */
public record ApprovalRequest(
    @NotNull Boolean approved,
    @Size(max = 500) String comment,
    @Size(max = 60) String approver) {}
