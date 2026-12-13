package com.example.orders.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.notifications.NotificationEntity;
import com.example.orders.notifications.Outbox;
import com.example.orders.webhooks.WebhookDeliveryEntity.Status;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(Outbox.class)
class WebhooksTest {

  @Autowired private WebhookEndpointRepository endpoints;
  @Autowired private WebhookDeliveryRepository deliveries;
  @Autowired private Outbox outbox;
  @Autowired private com.example.orders.notifications.NotificationRepository notifications;
  private Webhooks webhooks;
  private HttpServer server;
  private final AtomicInteger answer = new AtomicInteger(204);
  private final List<String[]> got = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    webhooks = new Webhooks(endpoints, deliveries, new ObjectMapper(), HttpClient.newHttpClient(), Clock.systemUTC());
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/hook", ex -> {
      String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      got.add(new String[] {ex.getRequestHeaders().getFirst("X-Webhook-Signature"), body, ex.getRequestHeaders().getFirst("X-Webhook-Attempt")});
      ex.sendResponseHeaders(answer.get(), -1);
      ex.close();
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
  }

  /** Outbox.send commits on its own (REQUIRES_NEW), so every message gets a job key no other test uses. */
  private NotificationEntity message(String template) {
    long jobKey = System.nanoTime();
    outbox.send(jobKey, "notify-customer", 1L, "Task_Notify", "ORDER", "ORD-1", "sam@example.com", template, "Your order ORD-1: " + template);
    return notifications.findByJobKey(jobKey).orElseThrow();
  }

  @Test
  void endpointsNeedAWebUrlAndShowTheSecretOnce() {
    assertThatThrownBy(() -> webhooks.add("ftp://example.com/x", null, "api")).hasMessageContaining("400");
    assertThatThrownBy(() -> webhooks.add("not a url", null, "api")).hasMessageContaining("400");
    assertThatThrownBy(() -> webhooks.add("https://example.com/x", List.of("bad-name!"), "api")).hasMessageContaining("events");
    var e = webhooks.add("https://example.com/x", List.of("order_completed", "ORDER_CANCELLED"), "api");
    assertThat(e.secret()).hasSize(48);
    assertThat(e.events()).containsExactly("ORDER_COMPLETED", "ORDER_CANCELLED");
    assertThat(webhooks.endpoints()).singleElement().satisfies(x -> assertThat(x.secret()).isNull());
    var entity = endpoints.findById(e.endpointId()).orElseThrow();
    assertThat(entity.wants("ORDER_COMPLETED")).isTrue();
    assertThat(entity.wants("ORDER_SHIPPED")).isFalse();
    assertThat(webhooks.add("http://localhost:1/x", null, "api").events()).containsExactly("*");
    webhooks.stop(e.endpointId());
    assertThat(webhooks.active()).hasSize(1);
  }

  @Test
  void sendsSignedOnceAndSaysWhetherWaitingHelps() {
    var e = webhooks.add(url(), null, "api");
    var endpoint = endpoints.findById(e.endpointId()).orElseThrow();
    NotificationEntity n = message("ORDER_COMPLETED");
    String id = webhooks.queue(endpoint, n);
    assertThat(webhooks.queue(endpoint, n)).as("one delivery per message and endpoint").isNull();

    answer.set(503);
    var first = webhooks.attempt(id);
    assertThat(first.delivered()).isFalse();
    assertThat(first.retryable()).isTrue();
    assertThat(first.attempt()).isEqualTo(1);
    assertThat(first.statusCode()).isEqualTo(503);

    answer.set(204);
    var second = webhooks.attempt(id);
    assertThat(second.delivered()).isTrue();
    assertThat(second.attempt()).isEqualTo(2);
    assertThat(webhooks.attempt(id).delivered()).as("delivered: not sent again").isTrue();
    assertThat(got).hasSize(2);
    assertThat(got.get(1)[0]).isEqualTo("sha256=" + Webhooks.sign(e.secret(), got.get(1)[1]));
    assertThat(got.get(1)[1]).contains("\"event\":\"ORDER_COMPLETED\"", "\"subjectId\":\"ORD-1\"").doesNotContain("sam@example.com");
    assertThat(got.get(1)[2]).isEqualTo("2");
    var d = webhooks.delivery(id);
    assertThat(d.status()).isEqualTo(Status.DELIVERED);
    assertThat(d.deliveredAt()).isNotNull();
    assertThat(webhooks.endpoints().get(0).deliveries()).containsEntry(Status.DELIVERED, 1L);
  }

  @Test
  void aRefusalOrNoAnswer() {
    var e = webhooks.add(url(), null, "api");
    var endpoint = endpoints.findById(e.endpointId()).orElseThrow();
    answer.set(400);
    String id = webhooks.queue(endpoint, message("ORDER_CANCELLED"));
    assertThat(webhooks.attempt(id).retryable()).as("a 400 won't change by waiting").isFalse();
    webhooks.giveUp(id);
    assertThat(webhooks.delivery(id).status()).isEqualTo(Status.FAILED);

    server.stop(0);
    String other = webhooks.queue(endpoint, message("ORDER_SHIPPED"));
    var noAnswer = webhooks.attempt(other);
    assertThat(noAnswer.retryable()).isTrue();
    assertThat(noAnswer.statusCode()).isNull();
    assertThat(noAnswer.error()).isNotBlank();
    assertThat(Webhooks.retryable(429)).isTrue();
    assertThat(Webhooks.retryable(301)).isFalse();
  }
}
