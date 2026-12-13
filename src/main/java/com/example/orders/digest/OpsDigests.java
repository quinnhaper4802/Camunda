package com.example.orders.digest;

import com.example.orders.digest.DigestSource.Figures;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Builds and keeps the daily ops digest: since the last digest (at most a week), the figures and what needs attention. */
@Service
public class OpsDigests {

  public static final String SCHEDULED = "SCHEDULED";
  public static final String REQUESTED = "REQUESTED";
  static final Duration FIRST_PERIOD = Duration.ofDays(1);
  static final Duration LONGEST_PERIOD = Duration.ofDays(7);
  private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM HH:mm 'UTC'", Locale.ENGLISH).withZone(ZoneOffset.UTC);

  public record Digest(String digestId, Long processInstanceKey, String trigger, String requestedBy, Instant periodFrom,
      Instant periodTo, Figures figures, List<String> attention, String text, String sentTo, Instant sentAt) {}

  private final OpsDigestRepository digests;
  private final DigestSource source;
  private final ObjectMapper json;
  private final Clock clock;

  @Autowired
  public OpsDigests(OpsDigestRepository digests, DigestSource source, ObjectMapper json) {
    this(digests, source, json, Clock.systemUTC());
  }

  OpsDigests(OpsDigestRepository digests, DigestSource source, ObjectMapper json, Clock clock) {
    this.digests = digests;
    this.source = source;
    this.json = json;
    this.clock = clock;
  }

  /** Builds the digest of this process instance, once: a job that comes again gets the same digest. */
  @Transactional
  public Digest collect(long processInstanceKey, String trigger, String requestedBy) {
    var existing = digests.findByProcessInstanceKey(processInstanceKey);
    if (existing.isPresent()) {
      return view(existing.get());
    }
    Instant to = clock.instant();
    Instant from = digests.findAllByOrderByPeriodToDesc(PageRequest.of(0, 1)).stream().findFirst()
        .map(OpsDigestEntity::getPeriodTo).filter(t -> t.isAfter(to.minus(LONGEST_PERIOD)) && t.isBefore(to))
        .orElse(to.minus(FIRST_PERIOD));
    Figures f = source.read(from, to);
    String id = "DIG-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    try {
      return view(digests.save(new OpsDigestEntity(id, processInstanceKey, trigger == null ? SCHEDULED : trigger, requestedBy,
          from, to, json.writeValueAsString(f), String.join("\n", attention(f)))));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The lines a person has to act on. */
  static List<String> attention(Figures f) {
    List<String> lines = new ArrayList<>();
    add(lines, f.openIncidents(), "open incident", "open incidents", "look at them in the Incidents tab");
    add(lines, f.tasksOverdue(), "user task is overdue", "user tasks are overdue", "see the Tasks tab");
    add(lines, f.ordersFailed(), "order failed", "orders failed", "since the last digest");
    add(lines, f.productsLow(), "product is at its reorder level", "products are at their reorder level", "and not restocked yet");
    add(lines, f.webhooksFailed(), "webhook delivery gave up", "webhook deliveries gave up", "since the last digest");
    add(lines, f.stockCountsWaiting(), "stock count waits for a manager", "stock counts wait for a manager", "in the Inventory tab");
    return lines;
  }

  private static void add(List<String> lines, long n, String one, String more, String hint) {
    if (n > 0) lines.add(n + " " + (n == 1 ? one : more) + " (" + hint + ")");
  }

  static String text(Instant from, Figures f, List<String> attention) {
    NumberFormat money = NumberFormat.getNumberInstance(Locale.ENGLISH);
    money.setMinimumFractionDigits(2);
    money.setMaximumFractionDigits(2);
    String head = "Ops digest since " + WHEN.format(from) + ": " + f.ordersPlaced() + " orders placed, " + f.ordersCompleted()
        + " completed (" + money.format(f.revenue().setScale(2, RoundingMode.HALF_UP)) + "), " + f.ordersFailed() + " failed; "
        + f.ordersRunning() + " running, " + f.tasksOpen() + " open user tasks.";
    return attention.isEmpty() ? head + " All quiet." : head + " Needs attention: " + String.join("; ", attention) + ".";
  }

  @Transactional
  public void sent(String digestId, String to) {
    entity(digestId).sent(to, clock.instant());
  }

  @Transactional(readOnly = true)
  public Digest get(String digestId) {
    return view(entity(digestId));
  }

  @Transactional(readOnly = true)
  public List<Digest> latest(int limit) {
    return digests.findAllByOrderByPeriodToDesc(PageRequest.of(0, limit)).stream().map(this::view).toList();
  }

  private Digest view(OpsDigestEntity d) {
    try {
      Figures f = json.readValue(d.getFigures(), Figures.class);
      List<String> attention = d.getAttention().isEmpty() ? List.of() : Arrays.asList(d.getAttention().split("\n"));
      return new Digest(d.getDigestId(), d.getProcessInstanceKey(), d.getTrigger(), d.getRequestedBy(), d.getPeriodFrom(),
          d.getPeriodTo(), f, attention, text(d.getPeriodFrom(), f, attention), d.getSentTo(), d.getSentAt());
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private OpsDigestEntity entity(String digestId) {
    return digests.findById(digestId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No digest " + digestId));
  }
}
