package com.example.orders.model;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Body of POST /orders/{id}/approval: the approver's decision. */
public record ApprovalRequest(
    @NotNull Boolean approved,
    @Size(max = 500) String comment) {}
