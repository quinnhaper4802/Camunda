package com.example.orders.order;

import com.example.orders.inventory.StockReservationEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Orders that look like the same order placed twice: the same customer, the same amount, a few minutes
 * apart (a double click, a retried request). Each group says whether the items are the same too.
 * Subscription orders are left out: they repeat on purpose.
 */
@Service
public class DuplicateOrders {

  public record Order(String orderId, OrderStatus status, boolean running, BigDecimal amount, String source,
      Instant createdAt) {}

  /** {@code sameItems}: every order of the group reserved the same products in the same numbers. */
  public record Group(String customerEmail, BigDecimal amount, boolean sameItems, long spanSeconds, List<Order> orders) {}

  public record Report(int days, int withinMinutes, long ordersChecked, long running, List<Group> groups) {}

  @PersistenceContext private EntityManager db;

  @Transactional(readOnly = true)
  public Report find(int days, int withinMinutes, Instant now) {
    Instant from = now.minus(Duration.ofDays(days));
    List<OrderEntity> recent = db.createQuery("select o from OrderEntity o where o.createdAt >= :from "
        + "and (o.source is null or o.source <> 'subscription') order by o.createdAt", OrderEntity.class)
        .setParameter("from", from).getResultList();
    Map<String, List<OrderEntity>> byCustomer = recent.stream().filter(o -> o.getCustomerEmail() != null)
        .collect(Collectors.groupingBy(o -> o.getCustomerEmail().toLowerCase(Locale.ROOT)));

    List<List<OrderEntity>> chains = new ArrayList<>();
    Duration window = Duration.ofMinutes(withinMinutes);
    for (List<OrderEntity> orders : byCustomer.values()) {
      // Same amount, each order at most the window after the one before
      Map<BigDecimal, List<OrderEntity>> byAmount = orders.stream()
          .collect(Collectors.groupingBy(o -> o.getAmount().stripTrailingZeros()));
      for (List<OrderEntity> same : byAmount.values()) {
        List<OrderEntity> chain = new ArrayList<>();
        for (OrderEntity o : same) {
          if (!chain.isEmpty() && Duration.between(chain.get(chain.size() - 1).getCreatedAt(), o.getCreatedAt()).compareTo(window) > 0) {
            if (chain.size() > 1) chains.add(chain);
            chain = new ArrayList<>();
          }
          chain.add(o);
        }
        if (chain.size() > 1) chains.add(chain);
      }
    }

    Map<String, Map<String, Integer>> items = items(chains.stream().flatMap(List::stream).map(OrderEntity::getOrderId).toList());
    List<Group> groups = chains.stream().map(chain -> {
      Map<String, Integer> first = items.get(chain.get(0).getOrderId());
      boolean sameItems = first != null && chain.stream().allMatch(o -> first.equals(items.get(o.getOrderId())));
      return new Group(chain.get(0).getCustomerEmail(), chain.get(0).getAmount(), sameItems,
          Duration.between(chain.get(0).getCreatedAt(), chain.get(chain.size() - 1).getCreatedAt()).toSeconds(),
          chain.stream().map(o -> new Order(o.getOrderId(), o.getStatus(), !o.getStatus().isFinal(), o.getAmount(),
              o.getSource(), o.getCreatedAt())).toList());
    }).sorted(Comparator.comparing((Group g) -> g.orders().get(g.orders().size() - 1).createdAt()).reversed()).toList();
    return new Report(days, withinMinutes, recent.size(),
        groups.stream().flatMap(g -> g.orders().stream().skip(1)).filter(Order::running).count(), groups);
  }

  /** sku -> quantity per order, from the stock reservations ("Reserve stock" records every line). */
  private Map<String, Map<String, Integer>> items(List<String> orderIds) {
    Map<String, Map<String, Integer>> items = new HashMap<>();
    for (int i = 0; i < orderIds.size(); i += 500) {
      for (StockReservationEntity r : db.createQuery("select r from StockReservationEntity r where r.orderId in :ids",
          StockReservationEntity.class).setParameter("ids", orderIds.subList(i, Math.min(orderIds.size(), i + 500))).getResultList()) {
        items.computeIfAbsent(r.getOrderId(), k -> new TreeMap<>()).merge(r.getSku(), r.getQuantity(), Integer::sum);
      }
    }
    return items;
  }
}
