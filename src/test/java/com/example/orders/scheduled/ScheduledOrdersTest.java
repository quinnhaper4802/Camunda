package com.example.orders.scheduled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.model.OrderItem;
import com.example.orders.model.OrderRequest;
import com.example.orders.scheduled.ScheduledOrderEntity.Status;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

@DataJpaTest
class ScheduledOrdersTest {

  static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");
  static final OrderRequest ORDER = new OrderRequest("sam@example.com", "STANDARD", 40, List.of(new OrderItem("LAMP-01", 2)),
      null, false, "WELCOME10", null, "1 Main St", "DE", true);

  @Autowired private ScheduledOrderRepository repository;
  private ScheduledOrders scheduled;

  @BeforeEach
  void setUp() {
    scheduled = new ScheduledOrders(repository, new ObjectMapper().registerModule(new JavaTimeModule()), Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void keepsTheOrderAsSentUntilItsTime() {
    var v = scheduled.create(ORDER, NOW.plus(Duration.ofHours(2)), "api");
    assertThat(v.scheduleId()).matches("SCH-[0-9A-F]{8}");
    assertThat(v.status()).isEqualTo(Status.SCHEDULED);
    assertThat(v.order()).isEqualTo(ORDER);
    assertThat(v.amount()).isEqualByComparingTo("40");
    assertThat(v.createdBy()).isEqualTo("api");

    String orderId = scheduled.orderIdFor(v.scheduleId());
    assertThat(orderId).matches("ORD-[0-9A-F]{8}");
    assertThat(scheduled.orderIdFor(v.scheduleId())).as("a retried job places the same order").isEqualTo(orderId);

    assertThat(scheduled.overview(10).scheduled()).isEqualTo(1);
    scheduled.ended(v.scheduleId(), Status.PLACED, null);
    var overview = scheduled.overview(10);
    assertThat(overview.scheduled()).isZero();
    assertThat(overview.latest()).extracting(ScheduledOrders.View::orderId).containsExactly(orderId);
  }

  @Test
  void tooSoonTooLateAndCancelling() {
    assertThatThrownBy(() -> scheduled.create(ORDER, NOW.plusSeconds(5), "api")).hasMessageContaining("400").hasMessageContaining("10 seconds");
    assertThatThrownBy(() -> scheduled.create(ORDER, NOW.plus(Duration.ofDays(366)), "api")).hasMessageContaining("a year");
    assertThatThrownBy(() -> scheduled.get("SCH-NOPE")).hasMessageContaining("404");

    var v = scheduled.create(ORDER, NOW.plus(Duration.ofMinutes(5)), "api");
    assertThat(scheduled.checkCancelling(v.scheduleId()).scheduleId()).isEqualTo(v.scheduleId());
    var late = new ScheduledOrders(repository, new ObjectMapper().registerModule(new JavaTimeModule()),
        Clock.fixed(NOW.plus(Duration.ofMinutes(6)), ZoneOffset.UTC));
    assertThatThrownBy(() -> late.checkCancelling(v.scheduleId())).hasMessageContaining("409").hasMessageContaining("too late");
    scheduled.ended(v.scheduleId(), Status.CANCELLED, "cancelled");
    assertThatThrownBy(() -> scheduled.checkCancelling(v.scheduleId())).hasMessageContaining("409").hasMessageContaining("cancelled");

    var gone = scheduled.create(ORDER, NOW.plus(Duration.ofMinutes(5)), "api");
    scheduled.notStarted(gone.scheduleId());
    assertThat(repository.findById(gone.scheduleId())).isEmpty();
  }
}
