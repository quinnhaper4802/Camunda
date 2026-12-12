package com.example.orders.scheduled;

import com.example.orders.model.OrderRequest;
import com.example.orders.scheduled.ScheduledOrderEntity.Status;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The data of scheduled-order: what to order, when, and how it ended. */
@Service
public class ScheduledOrders {

  /** At least this far ahead: closer than that, just place the order. */
  static final Duration EARLIEST = Duration.ofSeconds(10);
  static final Duration LATEST = Duration.ofDays(365);

  public record View(String scheduleId, String customerEmail, BigDecimal amount, Instant placeAt, Status status,
      String orderId, String reason, Long processInstanceKey, String createdBy, Instant createdAt, Instant updatedAt,
      OrderRequest order) {}

  public record Overview(long scheduled, List<View> upcoming, List<View> latest) {}

  private final ScheduledOrderRepository repository;
  private final ObjectMapper json;
  private final Clock clock;

  @Autowired
  public ScheduledOrders(ScheduledOrderRepository repository, ObjectMapper json) {
    this(repository, json, Clock.systemUTC());
  }

  ScheduledOrders(ScheduledOrderRepository repository, ObjectMapper json, Clock clock) {
    this.repository = repository;
    this.json = json;
    this.clock = clock;
  }

  /** 400 when placeAt is too close or too far. */
  @Transactional
  public View create(OrderRequest order, Instant placeAt, String by) {
    Instant now = clock.instant();
    if (placeAt == null || placeAt.isBefore(now.plus(EARLIEST))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "placeAt must be at least 10 seconds ahead; place the order now instead");
    }
    if (placeAt.isAfter(now.plus(LATEST))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "placeAt can be at most a year ahead");
    }
    String id = "SCH-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    try {
      return view(repository.save(new ScheduledOrderEntity(id, order.customerEmail(), BigDecimal.valueOf(order.amount()),
          json.writeValueAsString(order), placeAt, by, now)));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  @Transactional
  public void started(String scheduleId, long processInstanceKey) {
    entity(scheduleId).started(processInstanceKey);
  }

  /** Camunda didn't take it: there's nothing to wait for. */
  @Transactional
  public void notStarted(String scheduleId) {
    repository.deleteById(scheduleId);
  }

  @Transactional(readOnly = true)
  public View get(String scheduleId) {
    return view(entity(scheduleId));
  }

  /** 409 unless it still waits. */
  @Transactional(readOnly = true)
  public View checkCancelling(String scheduleId) {
    View v = get(scheduleId);
    if (v.status() == Status.SCHEDULED && !v.placeAt().isAfter(clock.instant())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Schedule " + scheduleId + " is being placed right now: too late to cancel");
    }
    if (v.status() != Status.SCHEDULED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Schedule " + scheduleId + " is " + v.status().name().toLowerCase()
          + (v.orderId() != null ? " (order " + v.orderId() + ")" : "") + ": nothing to cancel");
    }
    return v;
  }

  /** The order id to place: the one chosen before, so a retried job doesn't place a second order. */
  @Transactional
  public String orderIdFor(String scheduleId) {
    ScheduledOrderEntity e = entity(scheduleId);
    if (e.getOrderId() == null) {
      e.orderId("ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), clock.instant());
    }
    return e.getOrderId();
  }

  @Transactional
  public void ended(String scheduleId, Status status, String reason) {
    entity(scheduleId).end(status, reason, clock.instant());
  }

  public OrderRequest order(View v) {
    return v.order();
  }

  @Transactional(readOnly = true)
  public Overview overview(int limit) {
    return new Overview(repository.countByStatus(Status.SCHEDULED),
        repository.findByStatusOrderByPlaceAtAsc(Status.SCHEDULED, PageRequest.of(0, limit)).stream().map(this::view).toList(),
        repository.findAllByOrderByUpdatedAtDesc(PageRequest.of(0, limit)).stream()
            .filter(e -> e.getStatus() != Status.SCHEDULED).map(this::view).toList());
  }

  private ScheduledOrderEntity entity(String scheduleId) {
    return repository.findById(scheduleId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No scheduled order " + scheduleId));
  }

  private View view(ScheduledOrderEntity e) {
    try {
      return new View(e.getScheduleId(), e.getCustomerEmail(), e.getAmount(), e.getPlaceAt(), e.getStatus(), e.getOrderId(),
          e.getReason(), e.getProcessInstanceKey(), e.getCreatedBy(), e.getCreatedAt(), e.getUpdatedAt(),
          json.readValue(e.getRequest(), OrderRequest.class));
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
