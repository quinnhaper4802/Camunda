package com.example.orders.alerts;

import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductRepository;
import com.example.orders.order.OrderRepository;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.SearchResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;

/** Reads the value a rule watches, now. Throws when it can't be read. */
@Component
public class AlertValues {

  private static final List<OrderStatus> RUNNING = Arrays.stream(OrderStatus.values()).filter(s -> !s.isFinal()).toList();
  private static final List<OrderStatus> FAILED =
      Arrays.stream(OrderStatus.values()).filter(s -> s.isFinal() && s != OrderStatus.COMPLETED).toList();

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final ProductRepository products;

  public AlertValues(CamundaClient camunda, OrderRepository orders, ProductRepository products) {
    this.camunda = camunda;
    this.orders = orders;
    this.products = products;
  }

  public long value(AlertRule rule) {
    return switch (rule) {
      case CAMUNDA_UNREACHABLE -> unreachable();
      case OPEN_INCIDENTS -> total(camunda.newIncidentSearchRequest().filter(f -> f.state(IncidentState.ACTIVE)).page(p -> p.limit(1)).send().join());
      case APPROVALS_OVERDUE -> total(camunda.newUserTaskSearchRequest()
          .filter(f -> f.elementId(OrderProcessService.APPROVAL_TASK).state(UserTaskState.CREATED).dueDate(d -> d.lt(OffsetDateTime.now())))
          .page(p -> p.limit(1)).send().join());
      case RUNNING_ORDERS -> orders.countByStatusIn(RUNNING);
      // completedAt is only set for completed orders; the others don't change any more after their last status
      case ORDERS_FAILED -> orders.countByStatusInAndUpdatedAtAfter(FAILED, Instant.now().minus(Duration.ofHours(1)));
      case PRODUCTS_LOW -> products.findAll().stream().filter(AlertValues::low).count();
    };
  }

  /** A reorder level of 0 means nobody wants to reorder it; recalled and discontinued products can't be. */
  private static boolean low(ProductEntity p) {
    return p.getReorderLevel() > 0 && !p.isRecalled() && !p.isDiscontinued() && p.getStock() <= p.getReorderLevel();
  }

  private long unreachable() {
    try {
      camunda.newTopologyRequest().requestTimeout(Duration.ofSeconds(5)).send().join();
      return 0;
    } catch (RuntimeException e) {
      return 1;
    }
  }

  private static long total(SearchResponse<?> r) {
    return r.page() == null || r.page().totalItems() == null ? r.items().size() : r.page().totalItems();
  }
}
