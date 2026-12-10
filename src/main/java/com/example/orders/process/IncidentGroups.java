package com.example.orders.process;

import com.example.orders.ops.BulkActionService;
import com.example.orders.order.OrderRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.SearchResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Every open incident in Camunda, grouped by what went wrong: the process, the step, Camunda's error
 * type and the error message with the parts that differ per instance (ids, keys, long numbers, the
 * stack trace) taken out. 54 orders failing for the same reason make one line, not 54.
 */
@Service
public class IncidentGroups {

  private static final Logger log = LoggerFactory.getLogger(IncidentGroups.class);

  static final int PAGE = 1000;
  static final int LIMIT = 10_000;
  /** Instances named per group in the list; the rest are counted. */
  static final int LISTED = 20;
  /** At most this many instances are looked up to say which order, return... they belong to. */
  static final int SUBJECT_LOOKUPS = 2000;
  static final Duration CACHE_FOR = Duration.ofSeconds(10);
  static final int MAX_CAUSE = 300;
  static final int MAX_SAMPLE = 4000;

  private static final Pattern UUID = Pattern.compile(
      "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
  /** ORD-0A9B03E7, TRK-1234ABCD, RET-..., MANUAL-...: an id with a prefix, at least one digit in it. */
  private static final Pattern PREFIXED_ID = Pattern.compile("\\b[A-Z]{2,8}-(?=[0-9A-Z]*\\d)[0-9A-Z]{4,}\\b");
  private static final Pattern LONG_NUMBER = Pattern.compile("\\b\\d{4,}\\b");
  private static final Pattern SPACES = Pattern.compile("\\s+");

  private final CamundaClient camunda;
  private final OrderRepository orders;
  private final Map<Long, Definition> definitions = new ConcurrentHashMap<>();
  private volatile Overview cached;

  public IncidentGroups(CamundaClient camunda, OrderRepository orders) {
    this.camunda = camunda;
    this.orders = orders;
  }

  /** One open incident, as the search gives it. */
  record Item(long incidentKey, String processId, long processDefinitionKey, long processInstanceKey,
      String elementId, String errorType, String message, Instant created, Long jobKey) {}

  /** A process version: its number and the names of its elements. */
  record Definition(int version, Map<String, String> names) {}

  /** An instance with an incident of the group: which order, return, case... it is about. */
  public record Subject(long processInstanceKey, long incidentKey, Instant created, String type, String id,
      boolean inApp) {}

  public record Group(String id, String processId, String elementId, String elementName, String errorType,
      String cause, int count, int last24h, Instant oldest, Instant newest, List<Integer> versions,
      String sampleMessage, long sampleIncidentKey, Long sampleJobKey, List<Subject> subjects, int moreSubjects,
      List<String> retryOrderIds, int ordersInApp) {}

  public record Overview(Instant at, int total, int last24h, int processes, List<Group> groups, boolean truncated) {}

  public Overview overview() {
    Overview c = cached;
    if (c != null && c.at().plus(CACHE_FOR).isAfter(Instant.now())) {
      return c;
    }
    Instant now = Instant.now();
    List<Item> items = new ArrayList<>();
    String after = null;
    boolean truncated = false;
    while (true) {
      String cursor = after;
      SearchResponse<Incident> page = camunda.newIncidentSearchRequest()
          .filter(f -> f.state(IncidentState.ACTIVE))
          .page(p -> {
            p.limit(PAGE);
            if (cursor != null) {
              p.after(cursor);
            }
          })
          .send().join();
      page.items().forEach(i -> items.add(item(i)));
      if (page.items().size() < PAGE || page.page() == null || page.page().endCursor() == null) {
        break;
      }
      if (items.size() >= LIMIT) {
        truncated = true;
        break;
      }
      after = page.page().endCursor();
    }
    List<Group> groups = group(items, now);
    Overview overview = new Overview(now, items.size(),
        (int) items.stream().filter(i -> recent(i, now)).count(),
        (int) items.stream().map(Item::processId).distinct().count(),
        withNames(withSubjects(groups, items), items), truncated);
    cached = overview;
    return overview;
  }

  /**
   * The part of an error message that is the same for every instance failing for that reason: the
   * first line (no stack trace), with ids, UUIDs and numbers of 4 digits or more replaced.
   */
  static String cause(String message) {
    if (message == null || message.isBlank()) {
      return "(no message)";
    }
    String first = message.strip().split("\\R", 2)[0];
    first = UUID.matcher(first).replaceAll("<id>");
    first = PREFIXED_ID.matcher(first).replaceAll("<id>");
    first = LONG_NUMBER.matcher(first).replaceAll("<n>");
    first = SPACES.matcher(first).replaceAll(" ").strip();
    return first.length() <= MAX_CAUSE ? first : first.substring(0, MAX_CAUSE - 1) + "…";
  }

  static String key(Item i) {
    return i.processId() + "|" + i.elementId() + "|" + i.errorType() + "|" + cause(i.message());
  }

  /** Groups the incidents; most incidents first. Names, versions and subjects are filled in later. */
  static List<Group> group(List<Item> items, Instant now) {
    Map<String, List<Item>> byCause = new LinkedHashMap<>();
    items.forEach(i -> byCause.computeIfAbsent(key(i), k -> new ArrayList<>()).add(i));
    List<Group> groups = new ArrayList<>();
    byCause.forEach((key, list) -> {
      list.sort(Comparator.comparing(Item::created, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparingLong(Item::incidentKey));
      Item first = list.get(0);
      Item newest = list.get(list.size() - 1);
      String sample = newest.message() == null ? "" : newest.message().strip().replace("\r\n", "\n").replace("\t", "  ");
      groups.add(new Group(Integer.toHexString(key.hashCode()), first.processId(), first.elementId(), null,
          first.errorType(), cause(first.message()), list.size(),
          (int) list.stream().filter(i -> recent(i, now)).count(),
          first.created(), newest.created(), List.of(),
          sample.length() <= MAX_SAMPLE ? sample : sample.substring(0, MAX_SAMPLE - 1) + "…",
          newest.incidentKey(), newest.jobKey(),
          list.stream().map(i -> new Subject(i.processInstanceKey(), i.incidentKey(), i.created(), null, null, false))
              .toList(),
          0, List.of(), 0));
    });
    groups.sort(Comparator.comparingInt(Group::count).reversed()
        .thenComparing(Group::newest, Comparator.nullsLast(Comparator.reverseOrder()))
        .thenComparing(Group::processId).thenComparing(Group::elementId).thenComparing(Group::cause));
    return groups;
  }

  /**
   * Says which order, return, case... each instance is about (its orderId, returnId... variable),
   * keeps the oldest {@value #LISTED} per group, and picks the orders this app has, which the bulk
   * retry can take ({@value BulkActionService#MAX_ORDERS} at a time).
   */
  private List<Group> withSubjects(List<Group> groups, List<Item> items) {
    List<Long> keys = items.stream().map(Item::processInstanceKey).distinct().limit(SUBJECT_LOOKUPS).toList();
    Map<Long, Map<String, String>> ids = new HashMap<>();
    List<String> names = new ArrayList<>(InstanceFinder.SUBJECT_TYPE.keySet());
    for (int from = 0; from < keys.size(); from += 500) {
      List<Long> chunk = keys.subList(from, Math.min(keys.size(), from + 500));
      try {
        camunda.newVariableSearchRequest()
            .filter(f -> f.processInstanceKey(k -> k.in(chunk)).name(n -> n.in(names)))
            .page(p -> p.limit(Math.min(10_000, chunk.size() * names.size())))
            .send().join().items()
            .forEach(v -> {
              Map<String, String> m = ids.computeIfAbsent(v.getProcessInstanceKey(), k -> new HashMap<>());
              if (v.getScopeKey().equals(v.getProcessInstanceKey()) || !m.containsKey(v.getName())) {
                m.put(v.getName(), InstanceFinder.unquote(v.getValue()));
              }
            });
      } catch (RuntimeException e) {
        log.warn("Could not look up what {} instances with an incident are about: {}", chunk.size(), e.getMessage());
      }
    }
    // An instance can name an order this app doesn't have (one from an earlier database)
    List<String> orderIds = ids.values().stream().map(m -> m.get("orderId")).filter(Objects::nonNull).distinct().toList();
    Set<String> known = new HashSet<>();
    orders.findAllById(orderIds).forEach(e -> known.add(e.getOrderId()));

    return groups.stream().map(g -> {
      List<Subject> all = g.subjects().stream().map(s -> {
        Map<String, String> m = ids.getOrDefault(s.processInstanceKey(), Map.of());
        String var = InstanceFinder.subjectVariable(g.processId(), m);
        if (var == null) {
          return s;
        }
        String type = InstanceFinder.SUBJECT_TYPE.get(var);
        String id = m.get(var);
        return new Subject(s.processInstanceKey(), s.incidentKey(), s.created(), type, id,
            !"ORDER".equals(type) || known.contains(id));
      }).toList();
      List<String> inApp = all.stream().filter(s -> "ORDER".equals(s.type()) && s.inApp()).map(Subject::id)
          .distinct().toList();
      List<Subject> listed = all.subList(0, Math.min(LISTED, all.size()));
      return new Group(g.id(), g.processId(), g.elementId(), g.elementName(), g.errorType(), g.cause(), g.count(),
          g.last24h(), g.oldest(), g.newest(), g.versions(), g.sampleMessage(), g.sampleIncidentKey(),
          g.sampleJobKey(), listed, all.size() - listed.size(),
          inApp.subList(0, Math.min(BulkActionService.MAX_ORDERS, inApp.size())), inApp.size());
    }).toList();
  }

  /** The step's name and the process versions the incidents are on, from each version's BPMN. */
  private List<Group> withNames(List<Group> groups, List<Item> items) {
    Map<String, Set<Long>> definitionKeys = new HashMap<>();
    items.forEach(i -> definitionKeys.computeIfAbsent(Integer.toHexString(key(i).hashCode()), k -> new TreeSet<>())
        .add(i.processDefinitionKey()));
    return groups.stream().map(g -> {
      Set<Integer> versions = new TreeSet<>();
      String name = null;
      for (Long definitionKey : definitionKeys.getOrDefault(g.id(), Set.of())) {
        Definition d = definition(definitionKey);
        if (d == null) {
          continue;
        }
        versions.add(d.version());
        if (name == null) {
          name = d.names().get(g.elementId());
        }
      }
      return new Group(g.id(), g.processId(), g.elementId(), name, g.errorType(), g.cause(), g.count(), g.last24h(),
          g.oldest(), g.newest(), List.copyOf(versions), g.sampleMessage(), g.sampleIncidentKey(), g.sampleJobKey(),
          g.subjects(), g.moreSubjects(), g.retryOrderIds(), g.ordersInApp());
    }).toList();
  }

  private Definition definition(long key) {
    Definition d = definitions.get(key);
    if (d != null) {
      return d;
    }
    try {
      int version = camunda.newProcessDefinitionGetRequest(key).send().join().getVersion();
      Map<String, String> names = new HashMap<>();
      BpmnModel.parse(camunda.newProcessDefinitionGetXmlRequest(key).send().join()).elements()
          .forEach((id, el) -> {
            if (el.name() != null && !el.name().isBlank()) {
              names.put(id, el.name());
            }
          });
      d = new Definition(version, Map.copyOf(names));
      definitions.put(key, d);
      return d;
    } catch (RuntimeException e) {
      log.warn("Could not read process definition {}: {}", key, e.getMessage());
      return null;
    }
  }

  private static boolean recent(Item i, Instant now) {
    return i.created() != null && i.created().isAfter(now.minus(Duration.ofHours(24)));
  }

  private static Item item(Incident i) {
    return new Item(i.getIncidentKey(), i.getProcessDefinitionId(),
        i.getProcessDefinitionKey() == null ? 0 : i.getProcessDefinitionKey(),
        i.getProcessInstanceKey() == null ? 0 : i.getProcessInstanceKey(), i.getElementId(),
        i.getErrorType() == null ? "UNKNOWN" : i.getErrorType().name(), i.getErrorMessage(),
        i.getCreationTime() == null ? null : i.getCreationTime().toInstant(), i.getJobKey());
  }
}
