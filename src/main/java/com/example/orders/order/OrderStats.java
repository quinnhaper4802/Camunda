package com.example.orders.order;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Totals over ALL orders in the database (the order list only returns the latest ones).
 *
 * @param total all orders
 * @param running orders whose process hasn't ended
 * @param completed delivered orders
 * @param failed orders that ended without delivery (no stock, rejected, payment failed, cancelled)
 * @param revenue what customers paid for completed orders, after discounts
 * @param byStatus number of orders per status
 */
public record OrderStats(long total, long running, long completed, long failed, BigDecimal revenue,
    Map<OrderStatus, Long> byStatus) {}
