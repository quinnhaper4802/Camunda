package com.example.orders.fraud;

import com.example.orders.config.AppProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The fraud team's list of addresses and domains, changed at run time. The e-mail check of order-process
 * reads it for every order; an order that is already past that check is not affected by a change.
 */
@Service
public class Blocklist {

  public static final String BLOCK = "BLOCK";
  public static final String FLAG = "FLAG";
  private static final Logger LOG = LoggerFactory.getLogger(Blocklist.class);
  private static final Pattern DOMAIN = Pattern.compile("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");
  private static final Pattern ADDRESS = Pattern.compile("[^@\\s]{1,64}@" + DOMAIN.pattern());

  /** {@code builtIn}: from the configuration (APP_FRAUD_BLOCKED_DOMAINS); it can't be removed here. */
  public record Entry(String entryId, String value, String kind, String action, String reason, String addedBy,
      Instant createdAt, Instant expiresAt, long hits, String lastOrderId, Instant lastHitAt, boolean builtIn) {
    static Entry of(BlocklistEntryEntity e) {
      return new Entry(e.getEntryId(), e.getValue(), e.getValue().contains("@") ? "ADDRESS" : "DOMAIN", e.getAction(),
          e.getReason(), e.getAddedBy(), e.getCreatedAt(), e.getExpiresAt(), e.getHits(), e.getLastOrderId(),
          e.getLastHitAt(), false);
    }
  }

  /** What the list says about an address: the entry for the address wins over the one for its domain. */
  public record Match(String action, String value, String reason) {}

  private final BlocklistRepository entries;
  private final AppProperties properties;

  public Blocklist(BlocklistRepository entries, AppProperties properties) {
    this.entries = entries;
    this.properties = properties;
  }

  /** "Sam@Example.com " -> "sam@example.com"; "@example.com" -> "example.com". */
  static String normalize(String value) {
    String v = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    v = v.startsWith("@") ? v.substring(1) : v;
    if (!DOMAIN.matcher(v).matches() && !ADDRESS.matcher(v).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Give an e-mail address (sam@example.com) or a domain (example.com).");
    }
    return v;
  }

  /** Built-in domains first, then the newest entries; expired entries are left out. */
  @Transactional(readOnly = true)
  public List<Entry> list() {
    Instant now = Instant.now();
    var builtIn = builtInDomains().stream().map(d -> new Entry(null, d, "DOMAIN", BLOCK, "From the configuration (APP_FRAUD_BLOCKED_DOMAINS)",
        null, null, null, 0, null, null, true));
    var added = entries.findAllByOrderByCreatedAtDesc().stream().filter(e -> active(e, now)).map(Entry::of);
    return java.util.stream.Stream.concat(builtIn, added).toList();
  }

  @Transactional
  public Entry add(String value, String action, String reason, Integer days, String by) {
    String v = normalize(value);
    if (builtInDomains().contains(v)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, v + " is blocked by the configuration already.");
    }
    Optional<BlocklistEntryEntity> existing = entries.findByValue(v);
    if (existing.isPresent()) {
      if (active(existing.get(), Instant.now())) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, v + " is on the list already: remove it first to change it.");
      }
      entries.delete(existing.get());
      entries.flush();
    }
    BlocklistEntryEntity entry = entries.save(new BlocklistEntryEntity("BL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
        v, action, reason.strip(), by, days == null ? null : Instant.now().plus(Duration.ofDays(days))));
    LOG.info("[blocklist] {} added {} ({}): {}", by, v, action, reason);
    return Entry.of(entry);
  }

  @Transactional
  public void remove(String entryId, String by) {
    BlocklistEntryEntity entry = entries.findById(entryId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No blocklist entry " + entryId + "."));
    entries.delete(entry);
    LOG.info("[blocklist] {} removed {}", by, entry.getValue());
  }

  /**
   * Called by the e-mail check. Counts the hit on the entry that matched.
   *
   * @return empty if the address is on no list
   */
  @Transactional
  public Optional<Match> check(String email, String orderId) {
    String address = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    String domain = FraudService.domainOf(address);
    if (builtInDomains().contains(domain)) {
      return Optional.of(new Match(BLOCK, domain, "Blocked e-mail domain " + domain));
    }
    Instant now = Instant.now();
    Optional<BlocklistEntryEntity> hit = entries.findByValueIn(List.of(address, domain)).stream()
        .filter(e -> active(e, now))
        .min(Comparator.comparing((BlocklistEntryEntity e) -> !e.getValue().equals(address))); // the address before its domain
    hit.ifPresent(e -> e.hit(orderId));
    return hit.map(e -> new Match(e.getAction(), e.getValue(),
        (BLOCK.equals(e.getAction()) ? "Blocked: " : "On the watch list: ") + e.getValue() + " (" + e.getReason() + ")"));
  }

  private List<String> builtInDomains() {
    var fraud = properties.fraud();
    return fraud == null || fraud.blockedDomains() == null ? List.of()
        : fraud.blockedDomains().stream().map(d -> d.strip().toLowerCase(Locale.ROOT)).filter(d -> !d.isEmpty()).distinct().toList();
  }

  private static boolean active(BlocklistEntryEntity e, Instant now) {
    return e.getExpiresAt() == null || e.getExpiresAt().isAfter(now);
  }
}
