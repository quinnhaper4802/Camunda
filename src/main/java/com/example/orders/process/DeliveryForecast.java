package com.example.orders.process;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.ElementInstanceType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * When a running order will probably be delivered, and how likely it is to be: from the orders that were at
 * the same step before, what became of them, and how long those that were delivered still took. Only orders
 * that had waited there at least as long as this one count, so the forecast moves on while it waits.
 */
@Service
public class DeliveryForecast {

  static final Duration WINDOW = Duration.ofDays(30);
  static final int SAMPLE = 500;
  /** Fewer earlier orders than this are no basis for a forecast. */
  static final int MIN_SAMPLE = 5;

  /** An earlier order at the step: how long it was there, and from entering it to its delivery (null = not delivered). */
  record Past(long inStepMs, Long toDeliveryMs) {}

  /**
   * {@code basedOn}: earlier orders that were at this step at least as long; {@code delivered}: how many of them
   * were delivered; {@code likelyAt}: half of those were by then; {@code lateAt}: nine in ten.
   */
  public record Forecast(boolean available, String message, String elementId, String step, Instant since, int basedOn, int delivered,
      Instant likelyAt, Instant lateAt, boolean incident) {

    static Forecast none(String message) {
      return new Forecast(false, message, null, null, null, 0, 0, null, null, false);
    }
  }

  private final CamundaClient camunda;
  private final OrderService orders;
  private final OrderRepository repository;

  public DeliveryForecast(CamundaClient camunda, OrderService orders, OrderRepository repository) {
    this.camunda = camunda;
    this.orders = orders;
    this.repository = repository;
  }

  public Forecast of(String orderId) {
    OrderEntity order = orders.get(orderId);
    if (order.getStatus().isFinal()) {
      return Forecast.none("The order has ended.");
    }
    if (order.getProcessInstanceKey() == null) {
      return Forecast.none("The order has just started.");
    }
    try {
      List<Long> instances = new ArrayList<>(List.of(order.getProcessInstanceKey()));
      camunda.newProcessInstanceSearchRequest()
          .filter(f -> f.parentProcessInstanceKey(order.getProcessInstanceKey()).state(ProcessInstanceState.ACTIVE))
          .page(p -> p.limit(10)).send().join().items().forEach(c -> instances.add(c.getProcessInstanceKey()));
      ElementInstance here = camunda.newElementInstanceSearchRequest()
          .filter(f -> f.processInstanceKey(instances.get(instances.size() - 1)).state(ElementInstanceState.ACTIVE))
          .page(p -> p.limit(200)).send().join().items().stream()
          .filter(e -> e.getStartDate() != null
              && (CycleTimes.STEP_TYPES.contains(e.getType()) || e.getType() == ElementInstanceType.EVENT_BASED_GATEWAY))
          .max(Comparator.comparing(ElementInstance::getStartDate)).orElse(null);
      if (here == null) {
        return Forecast.none("The order is between two steps.");
      }
      Instant now = Instant.now();
      Instant since = here.getStartDate().toInstant();
      return forecast(here.getElementId(), here.getElementName() == null || here.getElementName().isBlank() ? here.getElementId() : here.getElementName(),
          since, now, past(here, instances.size() > 1, now), Boolean.TRUE.equals(here.getIncident()));
    } catch (ClientException e) {
      return Forecast.none("Camunda could not return the history: " + e.getMessage());
    }
  }

  /** The latest orders that left this step and have ended since. */
  private List<Past> past(ElementInstance here, boolean inChild, Instant now) {
    OffsetDateTime from = now.minus(WINDOW).atOffset(ZoneOffset.UTC);
    // Completed or cancelled: an order the customer cancelled while it waited there counts as well
    Map<Long, ElementInstance> byInstance = new HashMap<>();
    camunda.newElementInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(here.getProcessDefinitionId()).elementId(here.getElementId()).endDate(d -> d.gte(from)))
        .sort(s -> s.endDate().desc()).page(p -> p.limit(SAMPLE)).send().join().items().stream()
        .filter(e -> e.getStartDate() != null && e.getEndDate() != null)
        .forEach(e -> byInstance.merge(e.getProcessInstanceKey(), e, (a, b) -> a)); // the last time it was there
    if (byInstance.isEmpty()) {
      return List.of();
    }
    Map<Long, Long> rootOf = new HashMap<>();
    List<Long> keys = List.copyOf(byInstance.keySet());
    if (inChild) {
      camunda.newProcessInstanceSearchRequest().filter(f -> f.processInstanceKey(k -> k.in(keys))).page(p -> p.limit(SAMPLE))
          .send().join().items().stream().filter(p -> p.getParentProcessInstanceKey() != null)
          .forEach((ProcessInstance p) -> rootOf.put(p.getParentProcessInstanceKey(), p.getProcessInstanceKey()));
    } else {
      keys.forEach(k -> rootOf.put(k, k));
    }
    if (rootOf.isEmpty()) {
      return List.of();
    }
    return repository.findByProcessInstanceKeyIn(rootOf.keySet()).stream().filter(o -> o.getStatus().isFinal()).map(o -> {
      ElementInstance e = byInstance.get(rootOf.get(o.getProcessInstanceKey()));
      Instant entered = e.getStartDate().toInstant();
      return new Past(Duration.between(entered, e.getEndDate().toInstant()).toMillis(),
          o.getStatus() != OrderStatus.COMPLETED || o.getCompletedAt() == null ? null : Math.max(0, Duration.between(entered, o.getCompletedAt()).toMillis()));
    }).toList();
  }

  static Forecast forecast(String elementId, String step, Instant since, Instant now, List<Past> past, boolean incident) {
    long waited = Math.max(0, Duration.between(since, now).toMillis());
    List<Past> alike = past.stream().filter(p -> p.inStepMs() >= waited).toList();
    if (alike.size() < MIN_SAMPLE) {
      return new Forecast(false, past.size() < MIN_SAMPLE ? "Too few orders were at this step in the last 30 days."
          : "It has waited here longer than nearly all of the " + past.size() + " orders before it.", elementId, step, since, alike.size(), 0, null, null, incident);
    }
    List<Long> delivered = alike.stream().map(Past::toDeliveryMs).filter(java.util.Objects::nonNull).sorted().toList();
    boolean enough = delivered.size() >= MIN_SAMPLE;
    return new Forecast(true, null, elementId, step, since, alike.size(), delivered.size(),
        enough ? since.plusMillis(CycleTimes.percentile(delivered, 50)) : null,
        enough ? since.plusMillis(CycleTimes.percentile(delivered, 90)) : null, incident);
  }
}
