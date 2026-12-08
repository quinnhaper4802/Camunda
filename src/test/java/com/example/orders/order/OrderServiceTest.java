package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Order database logic against an in-memory H2 database. */
@DataJpaTest
@Import(OrderService.class)
class OrderServiceTest {

  @Autowired private OrderService service;

  @Test
  void registerIsIdempotentAndFillsInTheProcessInstanceKeyOnce() {
    service.register("ORD-1", null, "api", "ana@example.com", "STANDARD", 250.0);
    service.register("ORD-1", 11L, "api", "ana@example.com", "STANDARD", 250.0);
    OrderEntity order = service.register("ORD-1", 22L, "webhook", "other@example.com", "VIP", 1.0);

    assertThat(order.getProcessInstanceKey()).isEqualTo(11L);
    assertThat(order.getSource()).isEqualTo("api");
    assertThat(order.getAmount()).isEqualByComparingTo(new BigDecimal("250.00"));
    assertThat(order.getStatus()).isEqualTo(OrderStatus.RECEIVED);
    assertThat(service.latest(10)).hasSize(1);
  }

  @Test
  void unknownOrderThrowsNotFound() {
    assertThatThrownBy(() -> service.get("NOPE")).isInstanceOf(OrderNotFoundException.class);
  }

  @Test
  void paymentAndRefundAreRemembered() {
    service.register("ORD-2", 1L, "api", "a@example.com", "STANDARD", 80.0);
    assertThat(service.existingTransaction("ORD-2")).isEmpty();

    service.recordPayment("ORD-2", "TX-1");
    service.recordRefund("ORD-2", "RF-1");

    assertThat(service.existingTransaction("ORD-2")).contains("TX-1");
    assertThat(service.existingRefund("ORD-2")).contains("RF-1");
    assertThat(service.get("ORD-2").getStatus()).isEqualTo(OrderStatus.PAID);
  }

  @Test
  void notificationsMoveTheStatusAndShipmentNeverReopensAFinalOrder() {
    service.register("ORD-3", 1L, "api", "a@example.com", "STANDARD", 100.0);

    service.recordShipment("ORD-3", "TRK-1");
    assertThat(service.get("ORD-3").getStatus()).isEqualTo(OrderStatus.SHIPPED);

    service.recordNotification("ORD-3", "ORDER_COMPLETED", 108.456);
    OrderEntity order = service.get("ORD-3");
    assertThat(order.getStatus()).isEqualTo(OrderStatus.COMPLETED);
    assertThat(order.getAmountUsd()).isEqualByComparingTo(new BigDecimal("108.46"));
    assertThat(order.getLastNotification()).isEqualTo("ORDER_COMPLETED");

    service.recordShipment("ORD-3", "TRK-2"); // a late retry must not undo COMPLETED
    assertThat(service.get("ORD-3").getStatus()).isEqualTo(OrderStatus.COMPLETED);
  }

  @Test
  void updatesForUnknownOrdersAreSkipped() {
    service.recordPayment("GHOST", "TX-9");
    assertThat(service.latest(10)).isEmpty();
  }
}
