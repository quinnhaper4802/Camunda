package com.example.orders.process;

import com.example.orders.ops.RepairEntity;
import com.example.orders.ops.RepairRepository;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.response.CorrelateMessageResponse;
import io.camunda.client.api.search.enums.MessageSubscriptionState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.CorrelatedMessageSubscription;
import io.camunda.client.api.search.response.MessageSubscription;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.SearchResponse;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Who waits for which message: Camunda's message subscription search (open subscriptions: a process
 * instance waits at a catch event or receive task, or listens with an event sub-process) and the
 * correlated message subscription search (messages that arrived and where they went). The messages,
 * their correlation key expressions and the elements that use them come from the app's BPMN files.
 *
 * <p>An operator can also send a message with {@code newCorrelateMessageCommand}: unlike publishing
 * (which buffers the message for its time to live and never says whether anybody got it), correlating
 * answers right away with the process instance that received it, or fails when nobody waits.
 */
@Service
public class MessageSubscriptions {

  private static final Logger LOG = LoggerFactory.getLogger(MessageSubscriptions.class);
  static final Duration CACHE_FOR = Duration.ofSeconds(10);
  static final int RECENT = 15;
  static final int PER_INSTANCE = 100;
  public static final int MAX_VARIABLES = 20;

  /** How an element uses a message. */
  public static final String START = "START";
  public static final String EVENT_SUBPROCESS = "EVENT_SUBPROCESS";
  public static final String BOUNDARY = "BOUNDARY";
  public static final String CATCH = "CATCH";
  public static final String RECEIVE_TASK = "RECEIVE_TASK";

  private final CamundaClient camunda;
  private final RepairRepository log;
  private final List<Use> uses;
  private final AtomicReference<Overview> cached = new AtomicReference<>();
  private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
    Thread t = new Thread(r, "message-search");
    t.setDaemon(true);
    return t;
  });

  public MessageSubscriptions(CamundaClient camunda, RepairRepository log) throws IOException {
    this.camunda = camunda;
    this.log = log;
    this.uses = declared(new PathMatchingResourcePatternResolver().getResources("classpath*:camunda/*.bpmn"));
  }

  /** An element of a process that receives a message. */
  public record Use(String processId, String messageName, String correlationKey, String elementId, String elementName,
      String kind) {}

  /** One message of one process: where it's used, how many instances wait for it now and how many got it. */
  /**
   * {@code listensWhileRunning}: only event sub-processes receive it, so every running instance of the
   * process listens for it and {@code waiting} is the number of running instances.
   */
  public record MessageView(String processId, String messageName, String correlationKey, List<Use> elements,
      boolean startsInstances, boolean listensWhileRunning, long waiting, long received, Instant lastReceivedAt) {}

  public record Received(String processId, String messageName, String correlationKey, String elementId,
      String elementName, long processInstanceKey, Instant at) {}

  public record Overview(Instant at, List<MessageView> messages, List<Received> recent, long waiting) {}

  public record Waiting(String processId, String messageName, String correlationKey, String elementId,
      String elementName, String kind, long processInstanceKey, Instant since) {}

  public record InstanceMessages(boolean available, String message, List<Waiting> waiting, List<Received> received) {

    static InstanceMessages unavailable(String message) {
      return new InstanceMessages(false, message, List.of(), List.of());
    }
  }

  /** {@code orderId}: set when the message is keyed by the order id. */
  public record Correlated(String messageName, String correlationKey, long messageKey, long processInstanceKey,
      String processId, String orderId) {}

  public List<Use> uses() {
    return uses;
  }

  public Overview overview() {
    Overview current = cached.get();
    if (current != null && current.at().plus(CACHE_FOR).isAfter(Instant.now())) {
      return current;
    }
    Map<String, List<Use>> byMessage = new LinkedHashMap<>();
    uses.forEach(u -> byMessage.computeIfAbsent(u.processId() + "|" + u.messageName(), k -> new ArrayList<>()).add(u));

    List<CompletableFuture<MessageView>> views = byMessage.values().stream().map(list -> {
      Use first = list.get(0);
      boolean startsInstances = list.stream().allMatch(u -> START.equals(u.kind()));
      boolean listens = list.stream().allMatch(u -> EVENT_SUBPROCESS.equals(u.kind()));
      // The search keeps one subscription per element instance: of two event sub-processes listening on
      // the same instance, only one shows up. Every running instance listens, so count those instead.
      CompletableFuture<Long> waiting = startsInstances
          ? CompletableFuture.completedFuture(0L)
          : listens
          ? CompletableFuture.supplyAsync(() -> total(camunda.newProcessInstanceSearchRequest()
              .filter(f -> f.processDefinitionId(first.processId()).state(ProcessInstanceState.ACTIVE))
              .page(p -> p.limit(1)).send().join()), pool)
          : CompletableFuture.supplyAsync(() -> total(camunda.newMessageSubscriptionSearchRequest()
              .filter(f -> f.processDefinitionId(first.processId()).messageName(first.messageName())
                  .messageSubscriptionState(MessageSubscriptionState.CREATED))
              .page(p -> p.limit(1)).send().join()), pool);
      CompletableFuture<SearchResponse<CorrelatedMessageSubscription>> received = CompletableFuture.supplyAsync(
          () -> camunda.newCorrelatedMessageSubscriptionSearchRequest()
              .filter(f -> f.processDefinitionId(first.processId()).messageName(first.messageName()))
              .sort(s -> s.correlationTime().desc())
              .page(p -> p.limit(1)).send().join(), pool);
      return waiting.thenCombine(received, (w, r) -> new MessageView(first.processId(), first.messageName(),
          first.correlationKey(), List.copyOf(list), startsInstances, listens, w, total(r),
          r.items().isEmpty() ? null : instant(r.items().get(0).getCorrelationTime())));
    }).toList();

    List<Received> recent = camunda.newCorrelatedMessageSubscriptionSearchRequest()
        .sort(s -> s.correlationTime().desc())
        .page(p -> p.limit(RECENT))
        .send().join().items().stream().map(this::received).toList();
    List<MessageView> messages = views.stream().map(CompletableFuture::join).toList();
    Overview fresh = new Overview(Instant.now(), messages, recent,
        messages.stream().mapToLong(MessageView::waiting).sum());
    cached.set(fresh);
    return fresh;
  }

  /** What one process instance (and every instance it called) waits for, and the messages it got. */
  public InstanceMessages of(Long processInstanceKey) {
    if (processInstanceKey == null) {
      return InstanceMessages.unavailable("The process instance has not been registered yet.");
    }
    List<ProcessInstance> instances = new ArrayList<>();
    try {
      collect(camunda.newProcessInstanceGetRequest(processInstanceKey).send().join(), instances);
    } catch (ClientHttpException e) {
      if (e.code() == 404) {
        return InstanceMessages.unavailable("Camunda doesn't know the process instance yet (its search data lags a moment).");
      }
      throw e;
    }
    List<Waiting> waiting = new ArrayList<>();
    List<Received> received = new ArrayList<>();
    for (ProcessInstance instance : instances) {
      long key = instance.getProcessInstanceKey();
      String processId = instance.getProcessDefinitionId();
      for (MessageSubscription s : camunda.newMessageSubscriptionSearchRequest()
          .filter(f -> f.processInstanceKey(key).messageSubscriptionState(MessageSubscriptionState.CREATED))
          .page(p -> p.limit(PER_INSTANCE))
          .send().join().items()) {
        Use use = use(s.getProcessDefinitionId(), s.getElementId());
        if (use != null && EVENT_SUBPROCESS.equals(use.kind())) {
          continue; // added below from the BPMN: the search may miss some of them
        }
        waiting.add(new Waiting(s.getProcessDefinitionId(), s.getMessageName(), s.getCorrelationKey(),
            s.getElementId(), use == null ? s.getElementId() : use.elementName(),
            use == null ? CATCH : use.kind(), key, instant(s.getLastUpdatedDate())));
      }
      if (instance.getState() == ProcessInstanceState.ACTIVE) {
        Map<String, String> keyValues = new java.util.HashMap<>();
        uses.stream().filter(u -> u.processId().equals(processId) && EVENT_SUBPROCESS.equals(u.kind())).forEach(u -> {
          String value = keyValues.computeIfAbsent(String.valueOf(u.correlationKey()), expression -> keyValue(key, expression));
          waiting.add(new Waiting(processId, u.messageName(), value, u.elementId(), u.elementName(), u.kind(), key,
              instant(instance.getStartDate())));
        });
      }
      camunda.newCorrelatedMessageSubscriptionSearchRequest()
          .filter(f -> f.processInstanceKey(key))
          .sort(s -> s.correlationTime().asc())
          .page(p -> p.limit(PER_INSTANCE))
          .send().join().items().forEach(c -> received.add(received(c)));
    }
    // Waits first (what the instance is stuck on), then what it merely listens for
    waiting.sort(Comparator.comparing((Waiting w) -> EVENT_SUBPROCESS.equals(w.kind())).thenComparing(Waiting::messageName));
    received.sort(Comparator.comparing(Received::at, Comparator.nullsLast(Comparator.naturalOrder())));
    return new InstanceMessages(true, null, waiting, received);
  }

  /**
   * Sends a message to the one instance that waits for it. Fails with 404 when no instance waits for
   * this message with this key; refuses messages that only start new instances.
   */
  public Correlated correlate(String messageName, String correlationKey, Map<String, Object> variables, String operator) {
    List<Use> targets = uses.stream().filter(u -> u.messageName().equals(messageName)).toList();
    if (targets.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The app's processes don't use a message " + messageName + ".");
    }
    if (targets.stream().allMatch(u -> START.equals(u.kind()))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          messageName + " starts new process instances: it can't be sent from here.");
    }
    if (correlationKey == null || correlationKey.isBlank() || correlationKey.length() > 200) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give the correlation key (up to 200 characters).");
    }
    Map<String, Object> vars = variables == null ? Map.of() : variables;
    if (vars.size() > MAX_VARIABLES || vars.keySet().stream().anyMatch(k -> !k.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Variables: up to " + MAX_VARIABLES + ", names made of letters, digits and _ (not starting with a digit).");
    }
    CorrelateMessageResponse response;
    try {
      response = camunda.newCorrelateMessageCommand()
          .messageName(messageName)
          .correlationKey(correlationKey)
          .variables(vars)
          .send().join();
    } catch (ClientHttpException e) {
      if (e.code() == 404) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,
            "No process instance waits for " + messageName + " with the key " + correlationKey + " right now.");
      }
      throw e;
    }
    Use target = targets.stream().filter(u -> !START.equals(u.kind())).findFirst().orElseThrow();
    String orderId = "=orderId".equals(target.correlationKey()) ? correlationKey : null;
    String detail = "Sent message " + messageName + " (key " + correlationKey + ")"
        + (vars.isEmpty() ? "" : " with " + String.join(", ", vars.keySet()));
    log.save(new RepairEntity("REP-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), orderId,
        target.processId(), response.getProcessInstanceKey(), "SEND_MESSAGE", detail, operator));
    cached.set(null);
    LOG.info("[messages] {} by {} -> instance {}", detail, operator, response.getProcessInstanceKey());
    return new Correlated(messageName, correlationKey, response.getMessageKey(), response.getProcessInstanceKey(),
        target.processId(), orderId);
  }

  private void collect(ProcessInstance instance, List<ProcessInstance> instances) {
    instances.add(instance);
    if (instances.size() > 20) {
      return;
    }
    for (ProcessInstance child : camunda.newProcessInstanceSearchRequest()
        .filter(f -> f.parentProcessInstanceKey(instance.getProcessInstanceKey()))
        .send().join().items()) {
      collect(child, instances);
    }
  }

  /**
   * The value of a correlation key expression that names one variable ({@code =orderId}), read from the
   * instance's variables; other expressions are shown as they are.
   */
  String keyValue(long processInstanceKey, String expression) {
    if (expression == null || !expression.matches("=\\s*[A-Za-z_][A-Za-z0-9_]*\\s*")) {
      return expression;
    }
    String name = expression.substring(1).trim();
    var variables = camunda.newVariableSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).scopeKey(processInstanceKey).name(name))
        .page(p -> p.limit(1))
        .send().join().items();
    if (variables.isEmpty() || variables.get(0).getValue() == null) {
      return expression;
    }
    String value = variables.get(0).getValue();
    return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value;
  }

  private Received received(CorrelatedMessageSubscription c) {
    Use use = use(c.getProcessDefinitionId(), c.getElementId());
    return new Received(c.getProcessDefinitionId(), c.getMessageName(), c.getCorrelationKey(), c.getElementId(),
        use == null ? c.getElementId() : use.elementName(),
        c.getProcessInstanceKey() == null ? 0 : c.getProcessInstanceKey(), instant(c.getCorrelationTime()));
  }

  private Use use(String processId, String elementId) {
    return uses.stream().filter(u -> u.processId().equals(processId) && u.elementId().equals(elementId))
        .findFirst().orElse(null);
  }

  private static long total(SearchResponse<?> response) {
    return response.page() == null || response.page().totalItems() == null ? 0 : response.page().totalItems();
  }

  private static Instant instant(OffsetDateTime time) {
    return time == null ? null : time.toInstant();
  }

  /** Every element of the BPMN files that receives a message, with the message's correlation key expression. */
  static List<Use> declared(Resource[] files) throws IOException {
    List<Use> result = new ArrayList<>();
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    try {
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      for (Resource file : files) {
        Element root;
        try (InputStream in = file.getInputStream()) {
          root = factory.newDocumentBuilder().parse(in).getDocumentElement();
        }
        Map<String, String[]> messages = new LinkedHashMap<>();
        NodeList all = root.getElementsByTagNameNS("*", "*");
        for (int i = 0; i < all.getLength(); i++) {
          Element e = (Element) all.item(i);
          if ("message".equals(e.getLocalName()) && root.isSameNode(e.getParentNode())) {
            NodeList subscription = e.getElementsByTagNameNS("*", "subscription");
            String key = subscription.getLength() == 0 ? null : ((Element) subscription.item(0)).getAttribute("correlationKey");
            messages.put(e.getAttribute("id"), new String[] {e.getAttribute("name"), key});
          }
        }
        for (int i = 0; i < all.getLength(); i++) {
          Element e = (Element) all.item(i);
          Element element;
          String kind;
          if ("messageEventDefinition".equals(e.getLocalName()) && !e.getAttribute("messageRef").isEmpty()) {
            element = (Element) e.getParentNode();
            kind = switch (element.getLocalName()) {
              case "startEvent" -> element.getParentNode() instanceof Element p && "subProcess".equals(p.getLocalName())
                  && "true".equals(p.getAttribute("triggeredByEvent")) ? EVENT_SUBPROCESS : START;
              case "boundaryEvent" -> BOUNDARY;
              case "intermediateCatchEvent" -> CATCH;
              default -> null;
            };
          } else if ("receiveTask".equals(e.getLocalName()) && !e.getAttribute("messageRef").isEmpty()) {
            element = e;
            kind = RECEIVE_TASK;
          } else {
            continue;
          }
          String[] message = messages.get(e.getAttribute("messageRef"));
          if (kind == null || message == null) {
            continue;
          }
          String name = element.getAttribute("name");
          result.add(new Use(processOf(element), message[0], message[1], element.getAttribute("id"),
              name.isBlank() ? element.getAttribute("id") : name.replaceAll("\\s+", " "), kind));
        }
      }
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("Could not read the BPMN files: " + e.getMessage(), e);
    }
    result.sort(Comparator.comparing(Use::processId).thenComparing(Use::messageName));
    return List.copyOf(result);
  }

  private static String processOf(Node node) {
    for (Node n = node; n != null; n = n.getParentNode()) {
      if (n instanceof Element e && "process".equals(e.getLocalName())) {
        return e.getAttribute("id");
      }
    }
    return "?";
  }
}
