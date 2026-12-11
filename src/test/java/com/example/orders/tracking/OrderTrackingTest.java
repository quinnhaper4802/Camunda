package com.example.orders.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@Import({OrderService.class, Outbox.class, OrderTracking.class})
@TestPropertySource(properties = "app.tracking.secret=test-secret")
class OrderTrackingTest {

  @Autowired private OrderTracking tracking;
  @Autowired private OrderService orders;
  @Autowired private Outbox outbox;

  @Test
  void theTokenSignsTheOrderId() {
    String token = tracking.token("ORD-1");
    assertThat(token).hasSize(16).matches("[A-Za-z0-9_-]+").isEqualTo(tracking.token("ORD-1"));
    assertThat(tracking.token("ORD-2")).isNotEqualTo(token);
    assertThat(tracking.valid("ORD-1", token)).isTrue();
    assertThat(tracking.valid("ORD-2", token)).isFalse();
    assertThat(tracking.valid("ORD-1", null)).isFalse();
    assertThat(new OrderTracking(orders, outbox, "other-secret", "x").token("ORD-1")).as("another key").isNotEqualTo(token);
    assertThat(new OrderTracking(orders, outbox, "", "pw").token("ORD-1")).as("derived from the password")
        .isEqualTo(new OrderTracking(orders, outbox, " ", "pw").token("ORD-1"));
  }

  @Test
  void showsWhatTheCustomerMaySeeWithTheRightTokenOnly() {
    orders.register("ORD-1", null, "api", "sam@example.com", "STANDARD", 40.0);
    outbox.send(7L, "notify-customer", 1L, "Task_Notify", "ORDER", "ORD-1", "sam@example.com", "ORDER_COMPLETED", "Delivered.");
    var t = tracking.track("ORD-1", tracking.token("ORD-1"));
    assertThat(t.orderId()).isEqualTo("ORD-1");
    assertThat(t.stage()).isEqualTo(0);
    assertThat(t.label()).isEqualTo("We received your order");
    assertThat(t.updates()).extracting(OrderTracking.Update::text).containsExactly("Delivered.");
    assertThat(t.toString()).doesNotContain("sam@example.com");

    assertThatThrownBy(() -> tracking.track("ORD-1", "wrong")).hasMessageContaining("404");
    assertThatThrownBy(() -> tracking.track("ORD-9", tracking.token("ORD-9"))).hasMessageContaining("404").hasMessageContaining("not valid");
    assertThatThrownBy(() -> tracking.link("ORD-9")).isNotNull();
    assertThat(tracking.link("ORD-1").path()).isEqualTo("/track.html?order=ORD-1&t=" + tracking.token("ORD-1"));
  }

  @Test
  void everyStatusHasAWordForTheCustomer() {
    for (OrderStatus s : OrderStatus.values()) {
      assertThat(OrderTracking.LABEL).containsKey(s);
      assertThat(OrderTracking.STAGE.containsKey(s)).as(s.name()).isEqualTo(!s.isFinal() || s == OrderStatus.COMPLETED);
    }
  }
}
