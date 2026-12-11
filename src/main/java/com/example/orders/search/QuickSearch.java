package com.example.orders.search;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.response.ProcessInstance;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;

/**
 * Finds whatever somebody has in their hand: an order, return, case, recall or subscription id, a tracking
 * or payment number, an e-mail address, a product, a code, or a process instance key copied from Operate
 * (also the key of a child instance, such as an order's shipping process).
 */
@Service
public class QuickSearch {

  /** How many of each kind. */
  static final int EACH = 5;
  /** Call activities can nest; no process here goes deeper. */
  private static final int MAX_PARENTS = 5;

  /** {@code type}: what to open; {@code why}: the field that matched, when it isn't the id or name shown. */
  public record Hit(String type, String id, String title, String detail, String status, String why) {}

  /** The entities that have a process instance: type, entity, its id field and the fields shown. */
  private enum Started {
    ORDER("OrderEntity", "orderId", "e.customerEmail", "cast(e.status as string)"),
    RETURN("ReturnEntity", "returnId", "e.orderId", "cast(e.status as string)"),
    CASE("SupportCaseEntity", "caseId", "e.customerEmail", "e.status"),
    SUBSCRIPTION("SubscriptionEntity", "subscriptionId", "e.customerEmail", "e.status"),
    RECALL("RecallEntity", "recallId", "e.productName", "e.status");

    private final String entity;
    private final String id;
    private final String detail;
    private final String status;

    Started(String entity, String id, String detail, String status) {
      this.entity = entity;
      this.id = id;
      this.detail = detail;
      this.status = status;
    }
  }

  @PersistenceContext private EntityManager db;
  private final CamundaClient camunda;

  public QuickSearch(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public List<Hit> find(String text) {
    String term = text.strip();
    if (term.matches("\\d{10,19}")) {
      List<Hit> byKey = byInstance(term);
      if (!byKey.isEmpty()) {
        return byKey;
      }
    }
    String like = "%" + term.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    List<Hit> hits = new ArrayList<>();
    for (Started s : Started.values()) {
      hits.addAll(rows("select e." + s.id + ", e." + s.id + ", " + s.detail + ", " + s.status + ", '' from " + s.entity
          + " e where lower(e." + s.id + ") like :like escape '!' order by e.createdAt desc", s.name(), like));
    }
    // Numbers on a parcel, a bank statement or a label
    hits.addAll(number("ORDER", "OrderEntity", "orderId", "trackingNumber", "tracking number", like));
    hits.addAll(number("ORDER", "OrderEntity", "orderId", "transactionId", "payment", like));
    hits.addAll(number("ORDER", "OrderEntity", "orderId", "refundId", "refund", like));
    hits.addAll(number("RETURN", "ReturnEntity", "returnId", "returnLabel", "return label", like));
    hits.addAll(number("RETURN", "ReturnEntity", "returnId", "refundId", "refund", like));
    hits.addAll(rows("select lower(e.customerEmail), lower(e.customerEmail), concat(count(e), ' orders'), '', '' "
        + "from OrderEntity e where lower(e.customerEmail) like :like escape '!' group by lower(e.customerEmail) "
        + "order by max(e.createdAt) desc", "CUSTOMER", like));
    hits.addAll(rows("select e.sku, e.sku, e.name, '', '' from ProductEntity e where lower(e.sku) like :like escape '!' "
        + "or lower(e.name) like :like escape '!' order by e.sku", "PRODUCT", like));
    hits.addAll(rows("select e.code, e.code, e.description, '', '' from PromoCodeEntity e "
        + "where lower(e.code) like :like escape '!' order by e.code", "PROMO_CODE", like));
    hits.addAll(rows("select e.code, e.code, e.recipientEmail, '', '' from GiftCardEntity e "
        + "where lower(e.code) like :like escape '!' order by e.createdAt desc", "GIFT_CARD", like));
    return hits.stream().sorted((a, b) -> Boolean.compare(exact(b, term), exact(a, term))).toList();
  }

  private static boolean exact(Hit hit, String term) {
    return hit.id().equalsIgnoreCase(term) || hit.why() != null && hit.why().toLowerCase(Locale.ROOT)
        .endsWith(": " + term.toLowerCase(Locale.ROOT));
  }

  private List<Hit> number(String type, String entity, String id, String field, String what, String like) {
    return rows("select e." + id + ", e." + id + ", '', cast(e.status as string), concat('" + what + ": ', e." + field
        + ") from " + entity + " e where lower(e." + field + ") like :like escape '!' order by e.createdAt desc", type, like);
  }

  /** All names in the queries are constants of this class; only the text is a parameter. */
  private List<Hit> rows(String jpql, String type, String like) {
    return db.createQuery(jpql, Object[].class).setParameter("like", like).setMaxResults(EACH).getResultList().stream()
        .map(r -> new Hit(type, (String) r[0], (String) r[1], text(r[2]), text(r[3]), text(r[4]))).toList();
  }

  private static String text(Object value) {
    return value == null || value.toString().isBlank() ? null : value.toString();
  }

  /** What the instance belongs to: itself, or else the instance that called it. */
  private List<Hit> byInstance(String text) {
    long key;
    try {
      key = Long.parseLong(text);
    } catch (NumberFormatException e) {
      return List.of();
    }
    String why = "process instance " + key;
    for (int i = 0; i < MAX_PARENTS; i++) {
      List<Hit> found = startedWith(key, why);
      if (!found.isEmpty()) {
        return found;
      }
      try {
        ProcessInstance instance = camunda.newProcessInstanceGetRequest(key).send().join();
        if (instance.getParentProcessInstanceKey() == null) {
          return List.of();
        }
        why = "process instance " + text + " (" + instance.getProcessDefinitionId() + ", called by this one)";
        key = instance.getParentProcessInstanceKey();
      } catch (ClientException e) {
        return List.of(); // not a process instance, or Camunda can't be reached: search it as text
      }
    }
    return List.of();
  }

  private List<Hit> startedWith(long key, String why) {
    for (Started s : Started.values()) {
      List<Object[]> rows = db.createQuery("select e." + s.id + ", " + s.detail + ", " + s.status + " from " + s.entity
          + " e where e.processInstanceKey = :key", Object[].class).setParameter("key", key).setMaxResults(1).getResultList();
      if (!rows.isEmpty()) {
        Object[] r = rows.get(0);
        return List.of(new Hit(s.name(), (String) r[0], (String) r[0], text(r[1]), text(r[2]), why));
      }
    }
    return List.of();
  }
}
