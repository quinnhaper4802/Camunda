package com.example.orders.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

@DataJpaTest
class ActivityLogTest {

  /** Stands in for a real controller: only its names matter. */
  static class OrderController {
    public void confirmDelivery() {}
    public void placeOrder() {}
  }

  @Autowired private ActivityRepository repository;
  @Autowired private jakarta.persistence.EntityManager em;
  private final Instant now = Instant.parse("2026-12-11T10:00:00Z");
  private ActivityLog log;

  @BeforeEach
  void setUp() {
    log = new ActivityLog(em, repository, Clock.fixed(now, ZoneOffset.UTC), 30);
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("api", null, java.util.List.of()));
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  private MockHttpServletResponse call(String method, String pattern, String path, Map<String, String> vars, int status,
      String handler, String origin) throws Exception {
    MockHttpServletRequest req = new MockHttpServletRequest(method, path);
    req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
    req.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, vars);
    if (origin != null) req.addHeader("Origin", origin);
    MockHttpServletResponse res = new MockHttpServletResponse();
    res.setStatus(status);
    if (vars.isEmpty() && status == 201) res.setHeader("Location", "/orders/ORD-NEW");
    HandlerMethod h = new HandlerMethod(new OrderController(), OrderController.class.getMethod(handler));
    var interceptor = log.interceptor();
    interceptor.preHandle(req, res, h);
    interceptor.afterCompletion(req, res, h, null);
    return res;
  }

  @Test
  void writesChangesNotReads() throws Exception {
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("orderId", "ORD-1");
    call("POST", "/orders/{orderId}/delivery-confirmed", "/orders/ORD-1/delivery-confirmed", vars, 202, "confirmDelivery", "http://localhost:8081");
    call("POST", "/orders", "/orders", Map.of(), 201, "placeOrder", null);
    call("POST", "/orders/{orderId}/delivery-confirmed", "/orders/ORD-2/delivery-confirmed", Map.of("orderId", "ORD-2"), 409, "confirmDelivery", null);
    call("GET", "/orders/{orderId}", "/orders/ORD-1", vars, 200, "confirmDelivery", null);        // a read
    call("POST", "/promotions/quote", "/promotions/quote", Map.of(), 200, "placeOrder", null);    // a POST that only reads

    var page = log.find(null, null, false, null, 10);
    assertThat(page.entries()).hasSize(3);
    assertThat(page.more()).isFalse();
    var failed = page.entries().get(0);
    assertThat(failed.subject()).isEqualTo("ORD-2");
    assertThat(failed.status()).isEqualTo(409);
    var created = page.entries().get(1);
    assertThat(created.subject()).as("from the Location of what was created").isEqualTo("ORD-NEW");
    assertThat(created.client()).isEqualTo("api");
    var first = page.entries().get(2);
    assertThat(first.action()).isEqualTo("Order · confirm delivery");
    assertThat(first.user()).isEqualTo("api");
    assertThat(first.client()).isEqualTo("dashboard");
    assertThat(first.at()).isEqualTo(now);

    assertThat(log.find("ord-1", null, false, null, 10).entries()).extracting(ActivityLog.Entry::subject).containsExactly("ORD-1");
    assertThat(log.find("PLACE", null, false, null, 10).entries()).hasSize(1);
    assertThat(log.find(null, null, true, null, 10).entries()).extracting(ActivityLog.Entry::status).containsExactly(409);
    assertThat(log.find(null, "someone", false, null, 10).entries()).isEmpty();
    assertThat(log.find("100%_", null, false, null, 10).entries()).as("wildcards are text").isEmpty();
    var one = log.find(null, null, false, null, 1);
    assertThat(one.more()).isTrue();
    assertThat(log.find(null, null, false, one.entries().get(0).id(), 10).entries()).hasSize(2);
  }

  @Test
  void oldEntriesGo() throws Exception {
    call("DELETE", "/orders/{orderId}/tags/{tag}", "/orders/ORD-1/tags/vip", Map.of("orderId", "ORD-1"), 204, "placeOrder", null);
    new ActivityLog(em, repository, Clock.fixed(now.plus(Duration.ofDays(29)), ZoneOffset.UTC), 30).prune();
    assertThat(repository.count()).isEqualTo(1);
    new ActivityLog(em, repository, Clock.fixed(now.plus(Duration.ofDays(31)), ZoneOffset.UTC), 30).prune();
    assertThat(repository.count()).isZero();
  }

  @Test
  void namesInWords() {
    assertThat(ActivityLog.words("PromoCode")).isEqualTo("Promo Code");
    assertThat(ActivityLog.READS).contains("/orders/notes/count", "/orders/tags/find");
  }
}
