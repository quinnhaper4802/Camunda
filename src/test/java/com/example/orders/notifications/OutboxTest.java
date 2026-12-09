package com.example.orders.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The job key as deduplication id, against an in-memory H2 database. */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(Outbox.class)
class OutboxTest {

  @Autowired private Outbox outbox;
  @Autowired private NotificationRepository repository;

  @Test
  void aJobThatComesAgainDoesNotSendTwice() {
    repository.deleteAll();
    assertThat(outbox.send(101L, "notify-customer", 9L, "Task_NotifyCompleted", "ORDER", "ORD-1", "a@example.com",
        "ORDER_COMPLETED", "Order ORD-1 was delivered. Thank you!")).isTrue();
    // The same job again (its worker timed out, or completing it failed): counted, not sent
    assertThat(outbox.send(101L, "notify-customer", 9L, "Task_NotifyCompleted", "ORDER", "ORD-1", "a@example.com",
        "ORDER_COMPLETED", "Order ORD-1 was delivered. Thank you!")).isFalse();
    // Another job of the same order: a message of its own
    assertThat(outbox.send(102L, "notify-customer", 9L, "Task_NotifyDelayed", "ORDER", "ORD-1", "a@example.com",
        "DELIVERY_DELAYED", "Order ORD-1 is delayed.")).isTrue();
    outbox.send(103L, "notify-return", 11L, "Task_NotifyLabel", "RETURN", "RET-1", "a@example.com", "RETURN_LABEL", "Label");

    var messages = outbox.of("ORDER", "ORD-1");
    assertThat(messages).extracting(Outbox.Message::template).containsExactly("ORDER_COMPLETED", "DELIVERY_DELAYED");
    assertThat(messages.get(0).duplicates()).isEqualTo(1);
    assertThat(messages.get(0).lastDuplicateAt()).isNotNull();

    var overview = outbox.overview(null, null, 10);
    assertThat(overview.sent()).isEqualTo(3);
    assertThat(overview.duplicates()).isEqualTo(1);
    assertThat(overview.templates()).anySatisfy(t -> {
      assertThat(t.template()).isEqualTo("ORDER_COMPLETED");
      assertThat(t.duplicates()).isEqualTo(1);
    });
    assertThat(outbox.overview("RETURN", null, 10).latest()).extracting(Outbox.Message::subjectId).containsExactly("RET-1");
    assertThat(outbox.overview(null, "DELIVERY_DELAYED", 10).latest()).hasSize(1);
  }
}
