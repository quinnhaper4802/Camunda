package com.example.orders.digest;

import com.example.orders.alerts.AlertRule;
import com.example.orders.alerts.AlertValues;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Reads the figures a digest reports. Throws when Camunda can't be read (the job is tried again). */
@Component
public class DigestSource {

  /** What a digest counts. Orders: placed, completed (with their totals) and failed in the period; the rest is now. */
  public record Figures(long ordersPlaced, long ordersCompleted, BigDecimal revenue, long ordersFailed, long ordersRunning,
      long openIncidents, long tasksOpen, long tasksOverdue, long productsLow, long webhooksFailed, long stockCountsWaiting) {}

  private final EntityManager db;
  private final AlertValues alerts;
  private final CamundaClient camunda;

  public DigestSource(EntityManager db, AlertValues alerts, CamundaClient camunda) {
    this.db = db;
    this.alerts = alerts;
    this.camunda = camunda;
  }

  @Transactional(readOnly = true)
  public Figures read(Instant from, Instant to) {
    long placed = count("select count(o) from OrderEntity o where o.createdAt >= :from and o.createdAt < :to", from, to);
    Object[] done = (Object[]) db.createQuery("select count(o), coalesce(sum(o.total), 0) from OrderEntity o"
            + " where o.status = com.example.orders.order.OrderStatus.COMPLETED and o.completedAt >= :from and o.completedAt < :to")
        .setParameter("from", from).setParameter("to", to).getSingleResult();
    long failed = count("select count(o) from OrderEntity o where o.status <> com.example.orders.order.OrderStatus.COMPLETED"
        + " and o.status in :finals and o.updatedAt >= :from and o.updatedAt < :to", from, to);
    long webhooks = count("select count(d) from WebhookDeliveryEntity d where d.status = com.example.orders.webhooks.WebhookDeliveryEntity.Status.FAILED"
        + " and d.updatedAt >= :from and d.updatedAt < :to", from, to);
    long counts = ((Number) db.createQuery("select count(c) from StockCountEntity c"
        + " where c.status = com.example.orders.stockcount.StockCountEntity.Status.WAITING_APPROVAL").getSingleResult()).longValue();
    long tasksOpen = total(camunda.newUserTaskSearchRequest().filter(f -> f.state(UserTaskState.CREATED)).page(p -> p.limit(1)).send().join());
    long overdue = total(camunda.newUserTaskSearchRequest()
        .filter(f -> f.state(UserTaskState.CREATED).dueDate(d -> d.lt(OffsetDateTime.now()))).page(p -> p.limit(1)).send().join());
    return new Figures(placed, ((Number) done[0]).longValue(), new BigDecimal(done[1].toString()), failed,
        alerts.value(AlertRule.RUNNING_ORDERS), alerts.value(AlertRule.OPEN_INCIDENTS), tasksOpen, overdue,
        alerts.value(AlertRule.PRODUCTS_LOW), webhooks, counts);
  }

  private long count(String jpql, Instant from, Instant to) {
    var q = db.createQuery(jpql).setParameter("from", from).setParameter("to", to);
    if (jpql.contains(":finals")) {
      q.setParameter("finals", java.util.Arrays.stream(com.example.orders.order.OrderStatus.values()).filter(s -> s.isFinal()).toList());
    }
    return ((Number) q.getSingleResult()).longValue();
  }

  private static long total(io.camunda.client.api.search.response.SearchResponse<?> r) {
    return r.page() == null || r.page().totalItems() == null ? r.items().size() : r.page().totalItems();
  }
}
