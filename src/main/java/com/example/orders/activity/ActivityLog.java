package com.example.orders.activity;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The change history: every POST, PUT, PATCH and DELETE that reached a controller, written after the answer.
 * Requests that only read (quotes, counts, checks) are left out. The request body isn't kept: it may hold
 * addresses or card data, and the subject and the endpoint say what was changed.
 */
@Service
public class ActivityLog {

  private static final Logger LOG = LoggerFactory.getLogger(ActivityLog.class);
  private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");
  /** POSTs that only read or try something, or the webhook test receiver: they change nothing of the shop. */
  static final Set<String> READS = Set.of("/ops/alerts/check", "/ops/decisions/{decisionId}/try", "/orders/notes/count",
      "/orders/import/check", "/promotions/quote", "/shipping/quote", "/orders/tags/find", "/webhook-test/{name}");

  public record Entry(long id, Instant at, String user, String method, String pattern, String path, String subject,
      String action, int status, int millis, String client) {
    static Entry of(ActivityEntity e) {
      return new Entry(e.getId(), e.getAt(), e.getUsername(), e.getMethod(), e.getPattern(), e.getPath(), e.getSubject(),
          e.getAction(), e.getStatus(), e.getMillis(), e.getClient());
    }
  }

  /** {@code more}: older entries match too; ask again with {@code before} = the last id. */
  public record Page(List<Entry> entries, boolean more) {}

  private final EntityManager db;
  private final ActivityRepository repository;
  private final Clock clock;
  private final int keepDays;

  @Autowired
  public ActivityLog(EntityManager db, ActivityRepository repository, @Value("${app.activity.keep-days:90}") int keepDays) {
    this(db, repository, Clock.systemUTC(), keepDays);
  }

  ActivityLog(EntityManager db, ActivityRepository repository, Clock clock, int keepDays) {
    this.db = db;
    this.repository = repository;
    this.clock = clock;
    this.keepDays = keepDays;
  }

  /** The interceptor that calls {@link #record}: made by WebConfig, not a bean, so controller-only tests skip it. */
  public HandlerInterceptor interceptor() {
    String started = ActivityLog.class.getName() + ".started";
    return new HandlerInterceptor() {
      @Override
      public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.setAttribute(started, System.nanoTime());
        return true;
      }

      @Override
      public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        Object at = request.getAttribute(started);
        record(request, response, handler, ex, at == null ? System.nanoTime() : (Long) at);
      }
    };
  }

  /** Writes the request down if it was a change; never throws. */
  void record(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex, long startedNanos) {
    if (!WRITES.contains(request.getMethod()) || !(handler instanceof HandlerMethod method)) {
      return;
    }
    String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    if (pattern == null || READS.contains(pattern)) {
      return;
    }
    try {
      @SuppressWarnings("unchecked")
      Map<String, String> vars = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
      String subject = vars == null || vars.isEmpty() ? null : vars.values().iterator().next();
      String location = response.getHeader("Location");
      if (subject == null && location != null) {
        subject = location.substring(location.lastIndexOf('/') + 1);
      }
      int millis = (int) ((System.nanoTime() - startedNanos) / 1_000_000);
      Authentication auth = SecurityContextHolder.getContext().getAuthentication();
      boolean dashboard = request.getHeader("Origin") != null || "same-origin".equals(request.getHeader("Sec-Fetch-Site"));
      int status = ex != null && response.getStatus() < 400 ? 500 : response.getStatus();
      repository.save(new ActivityEntity(clock.instant(), auth == null ? null : auth.getName(), request.getMethod(), pattern,
          request.getRequestURI(), subject, action(method), status, millis, dashboard ? "dashboard" : "api"));
    } catch (RuntimeException e) {
      // The change itself is done: a full log must not turn it into an error
      LOG.warn("Could not write the change history: {}", e.toString());
    }
  }

  /** "OrderController.confirmDelivery" -> "Order · confirm delivery". */
  static String action(HandlerMethod method) {
    return words(method.getBeanType().getSimpleName().replaceFirst("Controller$", "")) + " · "
        + words(method.getMethod().getName()).toLowerCase(Locale.ROOT);
  }

  static String words(String camel) {
    return camel.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
  }

  /**
   * The latest changes, newest first. {@code text} matches the subject, the path or the action (any case);
   * {@code failed}: only answers of 400 and more.
   */
  @Transactional(readOnly = true)
  public Page find(String text, String user, boolean failed, Long before, int limit) {
    StringBuilder q = new StringBuilder("select a from ActivityEntity a where 1 = 1");
    if (text != null && !text.isBlank()) {
      q.append(" and (lower(a.subject) like :text escape '!' or lower(a.path) like :text escape '!' or lower(a.action) like :text escape '!')");
    }
    if (user != null && !user.isBlank()) q.append(" and a.username = :user");
    if (failed) q.append(" and a.status >= 400");
    if (before != null) q.append(" and a.id < :before");
    TypedQuery<ActivityEntity> query = db.createQuery(q.append(" order by a.id desc").toString(), ActivityEntity.class);
    if (text != null && !text.isBlank()) {
      query.setParameter("text", "%" + text.strip().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
    }
    if (user != null && !user.isBlank()) query.setParameter("user", user);
    if (before != null) query.setParameter("before", before);
    List<Entry> found = query.setMaxResults(limit + 1).getResultList().stream().map(Entry::of).toList();
    return new Page(found.subList(0, Math.min(limit, found.size())), found.size() > limit);
  }

  /** Entries older than {@code app.activity.keep-days} go, once an hour. */
  @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
  @Transactional
  public int prune() {
    return repository.deleteOlderThan(clock.instant().minus(Duration.ofDays(keepDays)));
  }
}
