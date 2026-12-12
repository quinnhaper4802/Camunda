package com.example.orders.workers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.notifications.Outbox;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.process.OrderPlacement;
import com.example.orders.recall.RecalledProductException;
import com.example.orders.scheduled.ScheduledOrderEntity.Status;
import com.example.orders.scheduled.ScheduledOrders;
import com.example.orders.scheduled.ScheduledOrders.View;
import io.camunda.client.exception.CamundaError;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ScheduledOrderWorkerTest {

  private final ScheduledOrders scheduled = mock(ScheduledOrders.class);
  private final OrderPlacement placement = mock(OrderPlacement.class);
  private final OrderRepository orders = mock(OrderRepository.class);
  private final ScheduledOrderWorker worker = new ScheduledOrderWorker(scheduled, placement, orders, mock(Outbox.class));

  private View view(Status status, String reason) {
    return new View("SCH-1", "sam@example.com", new BigDecimal("40.00"), Instant.parse("2026-12-24T08:00:00Z"), status, null,
        reason, 1L, "api", Instant.EPOCH, Instant.EPOCH, null);
  }

  @Test
  void placesOnceEvenWhenTheJobComesAgain() {
    when(scheduled.get("SCH-1")).thenReturn(view(Status.SCHEDULED, null));
    when(scheduled.orderIdFor("SCH-1")).thenReturn("ORD-1");
    when(orders.findById("ORD-1")).thenReturn(Optional.empty());
    assertThat(worker.place("SCH-1")).containsEntry("orderId", "ORD-1");
    verify(placement).place(eq("ORD-1"), eq("scheduled"), any());

    OrderEntity placed = mock(OrderEntity.class);
    when(placed.getProcessInstanceKey()).thenReturn(42L);
    when(orders.findById("ORD-1")).thenReturn(Optional.of(placed));
    OrderPlacement again = mock(OrderPlacement.class);
    new ScheduledOrderWorker(scheduled, again, orders, mock(Outbox.class)).place("SCH-1");
    verify(again, never()).place(any(), any(), any());
  }

  @Test
  void aRefusalIsABpmnErrorNotAnIncident() {
    when(scheduled.get("SCH-1")).thenReturn(view(Status.SCHEDULED, null));
    when(scheduled.orderIdFor("SCH-1")).thenReturn("ORD-1");
    when(orders.findById("ORD-1")).thenReturn(Optional.empty());
    doThrow(new RecalledProductException(List.of("LAMP-01"))).when(placement).check(any());
    assertThatThrownBy(() -> worker.place("SCH-1")).isInstanceOf(CamundaError.class);
    verify(scheduled).ended(eq("SCH-1"), eq(Status.REFUSED), any());
    verify(placement, never()).place(any(), any(), any());
  }

  @Test
  void tellsTheCustomerWhen() {
    assertThat(ScheduledOrderWorker.text("ORDER_SCHEDULED", view(Status.SCHEDULED, null)))
        .isEqualTo("We'll place your order of 40.00 EUR on 24 Dec 2026, 08:00 UTC. You can still cancel it until then.");
    assertThat(ScheduledOrderWorker.text("ORDER_SCHEDULE_FAILED", view(Status.REFUSED, "LAMP-01 was recalled")))
        .endsWith(": LAMP-01 was recalled.");
    assertThat(ScheduledOrderWorker.text("ORDER_SCHEDULE_CANCELLED", view(Status.CANCELLED, null))).startsWith("Cancelled:");
  }
}
