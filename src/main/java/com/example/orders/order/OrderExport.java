package com.example.orders.order;

import jakarta.persistence.EntityManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Orders as CSV, for a spreadsheet. The filter is the one of the dashboard's order list, but it runs
 * in the database over all orders (the list only holds the latest 200). Rows are written while they
 * are read, so a large export doesn't have to fit in memory.
 */
@Service
public class OrderExport {

  /** The chips above the dashboard's order list. */
  public enum Group { ALL, RUNNING, COMPLETED, FAILED, BACKORDER }

  /** Orders of a group created in [from, to), whose id, customer, source or status contains {@code text}. */
  public record Filter(Group group, String text, Instant from, Instant to) {}

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
  private static final int CLEAR_EVERY = 500;

  private final OrderRepository orders;
  private final EntityManager entities;

  public OrderExport(OrderRepository orders, EntityManager entities) {
    this.orders = orders;
    this.entities = entities;
  }

  @Transactional(readOnly = true)
  public long count(Filter f) {
    return orders.countForExport(statuses(f.group()), f.from(), f.to(), f.group() == Group.BACKORDER,
        like(f.text()), statusesNamed(f.text()));
  }

  /** Writes a header line and one line per order, newest first; returns how many orders. */
  @Transactional(readOnly = true)
  public int write(Filter f, ZoneId zone, Writer out) throws IOException {
    Map<String, Function<OrderEntity, Object>> columns = columns(zone);
    out.write(String.join(",", columns.keySet()) + "\r\n");
    int[] rows = {0};
    try (Stream<OrderEntity> found = orders.streamForExport(statuses(f.group()), f.from(), f.to(),
        f.group() == Group.BACKORDER, like(f.text()), statusesNamed(f.text()))) {
      found.forEach(o -> {
        try {
          out.write(columns.values().stream().map(c -> cell(c.apply(o))).collect(Collectors.joining(",")) + "\r\n");
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        if (++rows[0] % CLEAR_EVERY == 0) {
          entities.clear();
        }
      });
    } catch (UncheckedIOException e) {
      throw e.getCause();
    }
    return rows[0];
  }

  private static Map<String, Function<OrderEntity, Object>> columns(ZoneId zone) {
    Function<Instant, String> time = t -> t == null ? null : TIME.format(t.atZone(zone));
    Map<String, Function<OrderEntity, Object>> c = new LinkedHashMap<>();
    c.put("order_id", OrderEntity::getOrderId);
    c.put("created_at", o -> time.apply(o.getCreatedAt()));
    c.put("completed_at", o -> time.apply(o.getCompletedAt()));
    c.put("status", OrderEntity::getStatus);
    c.put("source", OrderEntity::getSource);
    c.put("customer_email", OrderEntity::getCustomerEmail);
    c.put("customer_tier", OrderEntity::getCustomerTier);
    c.put("amount_eur", OrderEntity::getAmount);
    c.put("discount_eur", OrderEntity::getDiscount);
    c.put("to_pay_eur", o -> o.getTotal() == null ? o.getAmount() : o.getTotal());
    c.put("gift_card_eur", OrderEntity::getGiftCardAmount);
    c.put("amount_usd", OrderEntity::getAmountUsd);
    c.put("promo_code", OrderEntity::getPromoCode);
    c.put("country", OrderEntity::getShippingCountry);
    c.put("carrier", OrderEntity::getCarrier);
    c.put("shipping_cost_eur", OrderEntity::getShippingCost);
    c.put("tracking_number", OrderEntity::getTrackingNumber);
    c.put("transaction_id", OrderEntity::getTransactionId);
    c.put("refund_id", OrderEntity::getRefundId);
    return c;
  }

  /**
   * One CSV cell: quoted when it has to be. Text a customer typed could start with a character that
   * makes a spreadsheet run it as a formula (= + - @ tab, carriage return): it gets an apostrophe.
   */
  static String cell(Object value) {
    if (value == null) {
      return "";
    }
    if (value instanceof BigDecimal number) {
      return number.toPlainString();
    }
    String text = value.toString();
    if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
      text = "'" + text;
    }
    return text.matches("(?s).*[\",\r\n].*") ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
  }

  static List<OrderStatus> statuses(Group group) {
    return Arrays.stream(OrderStatus.values()).filter(s -> switch (group) {
      case ALL -> true;
      case RUNNING, BACKORDER -> !s.isFinal();
      case COMPLETED -> s == OrderStatus.COMPLETED;
      case FAILED -> s.isFinal() && s != OrderStatus.COMPLETED;
    }).toList();
  }

  private static String term(String text) {
    return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
  }

  /** "contains the text", with the wildcards % and _ in it meant literally. */
  static String like(String text) {
    return "%" + term(text).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  static List<OrderStatus> statusesNamed(String text) {
    return Arrays.stream(OrderStatus.values())
        .filter(s -> s.name().toLowerCase(Locale.ROOT).contains(term(text))).toList();
  }
}
