package com.example.orders.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.example.orders.model.OrderItem;
import com.example.orders.order.OrderService;
import com.example.orders.subscriptions.SubscriptionService.Decision;
import com.example.orders.subscriptions.SubscriptionService.SubscriptionView;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Subscription rules and the idempotent steps of subscription-process, against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, SubscriptionService.class})
class SubscriptionServiceTest {

  private static final List<OrderItem> COFFEE = List.of(new OrderItem("COFFEE", 2));

  @Autowired private SubscriptionService subscriptions;
  @Autowired private OrderService orders;

  private String subscribe(String interval, Integer deliveries) {
    return subscriptions.create("mia@example.com", null, COFFEE, 30.0, null, interval, deliveries)
        .getSubscriptionId();
  }

  /** One cycle as the process runs it: prepare, the order process ends with the template, record. */
  private Decision cycle(String id, String orderTemplate) {
    String orderId = subscriptions.prepareOrder(id);
    orders.register(orderId, 1L, "subscription", "mia@example.com", "STANDARD", 30.0);
    orders.recordNotification(orderId, orderTemplate, null);
    return subscriptions.recordOrder(id);
  }

  @Test
  void aNewSubscriptionStartsActiveWithTheFirstOrderDueNow() {
    String id = subscribe("p7d", null);

    SubscriptionView s = subscriptions.subscription(id);
    assertThat(s.status()).isEqualTo(SubscriptionStatus.ACTIVE);
    assertThat(s.interval()).isEqualTo("PT168H"); // java.time.Duration text
    assertThat(s.nextDeliveryAt()).isEqualTo(s.createdAt());
    assertThat(s.customerTier()).isEqualTo("STANDARD");
    assertThat(s.paymentMethod()).isEqualTo("VISA");
    assertThat(s.items()).containsExactly(new OrderItem("COFFEE", 2));
    assertThat(s.orders()).isEmpty();
  }

  @Test
  void theIntervalMustBeAnIsoDurationBetween30SecondsAndAYear() {
    assertThatThrownBy(() -> subscribe("PT10S", null)).isInstanceOf(InvalidIntervalException.class);
    assertThatThrownBy(() -> subscribe("P400D", null)).isInstanceOf(InvalidIntervalException.class);
    assertThatThrownBy(() -> subscribe("weekly", null)).isInstanceOf(InvalidIntervalException.class)
        .hasMessageContaining("ISO-8601");
    assertThat(SubscriptionService.parseInterval("PT30S")).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  void prepareOrderGivesARetriedJobTheSameOrder() {
    String id = subscribe("P7D", null);

    assertThat(subscriptions.prepareOrder(id)).isEqualTo(id + "-1");
    assertThat(subscriptions.prepareOrder(id)).isEqualTo(id + "-1");
    assertThat(subscriptions.subscription(id).ordersPlaced()).isEqualTo(1);
  }

  @Test
  void aDeliveredOrderIsCountedAndTheNextDateFollowsTheSchedule() {
    String id = subscribe("P7D", null);
    Instant first = subscriptions.subscription(id).nextDeliveryAt();

    Decision decision = cycle(id, "ORDER_COMPLETED");

    assertThat(decision.next()).isEqualTo(SubscriptionStatus.NEXT_CONTINUE);
    assertThat(decision.ordersDelivered()).isEqualTo(1);
    assertThat(decision.nextDeliveryAt()).isEqualTo(first.plus(Duration.ofDays(7)));
    // A retried "record" job doesn't count the order twice
    assertThat(subscriptions.recordOrder(id).ordersDelivered()).isEqualTo(1);
    SubscriptionView s = subscriptions.subscription(id);
    assertThat(s.orders()).extracting(SubscriptionService.SubscriptionOrder::orderId).containsExactly(id + "-1");
  }

  @Test
  void theLastOrderCompletesTheSubscription() {
    String id = subscribe("P7D", 2);

    assertThat(cycle(id, "ORDER_COMPLETED").next()).isEqualTo(SubscriptionStatus.NEXT_CONTINUE);
    assertThat(cycle(id, "ORDER_COMPLETED").next()).isEqualTo(SubscriptionStatus.NEXT_DONE);

    subscriptions.recordNotification(id, "SUBSCRIPTION_COMPLETED");
    SubscriptionView s = subscriptions.subscription(id);
    assertThat(s.status()).isEqualTo(SubscriptionStatus.COMPLETED);
    assertThat(s.endedAt()).isNotNull();
    assertThat(s.nextDeliveryAt()).isNull();
  }

  @Test
  void twoFailedOrdersInARowStopTheSubscription() {
    String id = subscribe("P7D", null);

    assertThat(cycle(id, "PAYMENT_FAILED").next()).isEqualTo(SubscriptionStatus.NEXT_CONTINUE);
    assertThat(cycle(id, "ORDER_COMPLETED").next()).isEqualTo(SubscriptionStatus.NEXT_CONTINUE); // resets
    assertThat(cycle(id, "OUT_OF_STOCK").next()).isEqualTo(SubscriptionStatus.NEXT_CONTINUE);
    assertThat(cycle(id, "PAYMENT_FAILED").next()).isEqualTo(SubscriptionStatus.NEXT_STOPPED);
    assertThat(subscriptions.subscription(id).ordersDelivered()).isEqualTo(1);
  }

  @Test
  void anOrderThatTookLongerThanTheIntervalSkipsTheMissedDates() {
    Instant start = Instant.parse("2026-01-01T00:00:00Z");
    Duration week = Duration.ofDays(7);

    assertThat(SubscriptionService.nextAfter(start, week, start.plusSeconds(60))).isEqualTo(start.plus(week));
    assertThat(SubscriptionService.nextAfter(start, week, start.plus(Duration.ofDays(15))))
        .isEqualTo(start.plus(Duration.ofDays(21)));
    assertThat(SubscriptionService.nextAfter(start, week, start.plus(week))).isEqualTo(start.plus(Duration.ofDays(14)));
  }

  @Test
  void onlyOneRequestWaitsAtATimeAndItMustFitTheStatus() {
    String id = subscribe("P7D", null);

    assertThatThrownBy(() -> subscriptions.requestAction(id, SubscriptionStatus.RESUME))
        .isInstanceOf(SubscriptionConflictException.class).hasMessageContaining("ACTIVE");
    subscriptions.requestAction(id, SubscriptionStatus.PAUSE);
    assertThatThrownBy(() -> subscriptions.requestAction(id, SubscriptionStatus.CANCEL))
        .isInstanceOf(SubscriptionConflictException.class).hasMessageContaining("PAUSE");

    subscriptions.clearAction(id, SubscriptionStatus.PAUSE); // sending the message failed
    subscriptions.requestAction(id, SubscriptionStatus.SKIP);
    assertThat(subscriptions.subscription(id).pendingAction()).isEqualTo(SubscriptionStatus.SKIP);
    assertThatThrownBy(() -> subscriptions.requestAction("SUB-NOPE", SubscriptionStatus.SKIP))
        .isInstanceOf(SubscriptionNotFoundException.class);
  }

  @Test
  void skipMovesTheNextOrderOneIntervalLaterOnce() {
    String id = subscribe("P7D", null);
    cycle(id, "ORDER_COMPLETED");
    Instant planned = subscriptions.subscription(id).nextDeliveryAt();

    subscriptions.requestAction(id, SubscriptionStatus.SKIP);
    assertThat(subscriptions.skip(id)).isEqualTo(planned.plus(Duration.ofDays(7)));
    // A retried job finds no waiting request and changes nothing
    assertThat(subscriptions.skip(id)).isEqualTo(planned.plus(Duration.ofDays(7)));
    assertThat(subscriptions.subscription(id).pendingAction()).isNull();
  }

  @Test
  void pauseHidesTheNextDateAndResumePlansItOneIntervalFromNow() {
    String id = subscribe("P7D", null);
    cycle(id, "ORDER_COMPLETED");

    subscriptions.requestAction(id, SubscriptionStatus.PAUSE);
    subscriptions.pause(id);
    SubscriptionView paused = subscriptions.subscription(id);
    assertThat(paused.status()).isEqualTo(SubscriptionStatus.PAUSED);
    assertThat(paused.pendingAction()).isNull();
    assertThat(paused.nextDeliveryAt()).isNull();
    assertThatThrownBy(() -> subscriptions.requestAction(id, SubscriptionStatus.SKIP))
        .isInstanceOf(SubscriptionConflictException.class);

    subscriptions.requestAction(id, SubscriptionStatus.RESUME);
    Instant next = subscriptions.resume(id);
    assertThat(next).isCloseTo(Instant.now().plus(Duration.ofDays(7)), within(1, ChronoUnit.MINUTES));
    assertThat(subscriptions.subscription(id).status()).isEqualTo(SubscriptionStatus.ACTIVE);
  }

  @Test
  void aCancelledSubscriptionTakesNoMoreRequests() {
    String id = subscribe("P7D", null);
    subscriptions.requestAction(id, SubscriptionStatus.CANCEL);

    subscriptions.recordNotification(id, "SUBSCRIPTION_CANCELLED");
    SubscriptionView s = subscriptions.subscription(id);
    assertThat(s.status()).isEqualTo(SubscriptionStatus.CANCELLED);
    assertThat(s.pendingAction()).isNull();
    assertThatThrownBy(() -> subscriptions.requestAction(id, SubscriptionStatus.CANCEL))
        .isInstanceOf(SubscriptionConflictException.class);
    // A late notification doesn't change a final status
    subscriptions.recordNotification(id, "SUBSCRIPTION_STOPPED");
    assertThat(subscriptions.subscription(id).status()).isEqualTo(SubscriptionStatus.CANCELLED);
  }
}
