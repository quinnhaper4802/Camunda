package com.example.orders.tags;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Tags on orders, for what the team wants to find again: "vip-event", "call-back", "wrong-address".
 * Like notes they live in the app and not in the process: no gateway or worker reads them.
 */
@Service
public class OrderTags {

  static final int MAX_PER_ORDER = 10;
  private static final Pattern VALID = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}-]{0,29}");

  public record TagCount(String tag, long orders) {}

  private final OrderTagRepository tags;
  private final OrderService orders;

  public OrderTags(OrderTagRepository tags, OrderService orders) {
    this.tags = tags;
    this.orders = orders;
  }

  /** "  Call back " and "#call-back" are the same tag: lower case, with dashes for spaces. */
  static String normalize(String tag) {
    String t = tag == null ? "" : tag.strip().toLowerCase(Locale.ROOT).replaceFirst("^#", "").replaceAll("[\\s_-]+", "-")
        .replaceAll("-$", "");
    if (!VALID.matcher(t).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "A tag has 1 to 30 letters, digits and dashes, and starts with a letter or digit.");
    }
    return t;
  }

  @Transactional(readOnly = true)
  public List<String> of(String orderId) {
    orders.get(orderId); // unknown order: 404
    return list(orderId);
  }

  private List<String> list(String orderId) {
    return tags.findByOrderIdOrderByTag(orderId).stream().map(OrderTagEntity::getTag).toList();
  }

  /** Adding a tag the order already has changes nothing. */
  @Transactional
  public List<String> add(String orderId, String text, String login) {
    String tag = normalize(text);
    orders.getForUpdate(orderId); // one change at a time, so the limit holds
    List<String> before = list(orderId);
    if (before.contains(tag)) {
      return before;
    }
    if (before.size() >= MAX_PER_ORDER) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Order " + orderId + " has " + MAX_PER_ORDER + " tags already.");
    }
    tags.save(new OrderTagEntity(orderId, tag, login));
    return list(orderId);
  }

  @Transactional
  public void remove(String orderId, String text) {
    String tag = normalize(text);
    tags.delete(tags.findById(OrderTagEntity.id(orderId, tag)).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.NOT_FOUND, "Order " + orderId + " has no tag " + tag + ".")));
  }

  /** Every tag in use, the most used first. */
  @Transactional(readOnly = true)
  public List<TagCount> all() {
    return tags.countByTag().stream().map(r -> new TagCount((String) r[0], (Long) r[1])).toList();
  }

  /** The tags of each of these orders; orders without any are missing. */
  @Transactional(readOnly = true)
  public Map<String, List<String>> ofAll(Collection<String> orderIds) {
    return orderIds.isEmpty() ? Map.of() : tags.findByOrderIdInOrderByTag(orderIds).stream()
        .collect(Collectors.groupingBy(OrderTagEntity::getOrderId, Collectors.mapping(OrderTagEntity::getTag, Collectors.toList())));
  }

  /** Newest first. */
  @Transactional(readOnly = true)
  public List<OrderEntity> ordersWith(String tag, int limit) {
    return tags.ordersWith(normalize(tag), PageRequest.of(0, limit));
  }
}
