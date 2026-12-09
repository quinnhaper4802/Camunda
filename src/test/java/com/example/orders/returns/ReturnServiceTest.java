package com.example.orders.returns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.config.AppProperties;
import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** Return rules and the idempotent steps of return-process, against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, InventoryService.class, ReturnService.class,
    com.example.orders.giftcards.GiftCardService.class, ReturnServiceTest.Config.class})
class ReturnServiceTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      return properties(Duration.ofDays(14));
    }
  }

  static AppProperties properties(Duration window) {
    return new AppProperties(null, null, null, null, new AppProperties.Returns(window, Duration.ofDays(14)), null, null, null, null);
  }

  @Autowired private ReturnService returns;
  @Autowired private ReturnRepository repository;
  @Autowired private OrderService orders;
  @Autowired private InventoryService inventory;
  @Autowired private com.example.orders.giftcards.GiftCardService giftCards;
  @Autowired private com.example.orders.support.SupportActionRepository supportSteps;

  @BeforeEach
  void deliveredOrder() {
    inventory.save("MOUSE", "Mouse", 10, 0, 20);
    deliver("ORD-1", 2);
    orders.register("ORD-RUNNING", 2L, "api", "bo@example.com", "STANDARD", 50.0);
  }

  private void deliver(String orderId, int mice) {
    orders.register(orderId, 1L, "api", "ana@example.com", "STANDARD", 120.0);
    inventory.reserve(orderId, 1, "MOUSE", mice);
    inventory.commit(orderId);
    orders.recordNotification(orderId, "ORDER_COMPLETED", null);
  }

  @Test
  void onlyDeliveredOrdersCanBeReturned() {
    assertThatThrownBy(() -> returns.open("ORD-RUNNING", "CHANGED_MIND", null))
        .isInstanceOf(ReturnConflictException.class)
        .hasMessageContaining("only delivered");
    assertThatThrownBy(() -> returns.open("NOPE", "CHANGED_MIND", null))
        .isInstanceOf(OrderNotFoundException.class);
    assertThat(returns.windowEnd(orders.get("ORD-RUNNING"))).isNull();
  }

  @Test
  void anOrderHasAtMostOneReturnUnlessTheEarlierOneExpired() {
    ReturnEntity first = returns.open("ORD-1", "WRONG_ITEM", "Ordered black, got white");
    assertThat(first.getReturnId()).startsWith("RET-");
    assertThat(first.getStatus()).isEqualTo(ReturnStatus.REQUESTED);
    assertThat(returns.windowEnd(orders.get("ORD-1"))).isNotNull();

    assertThatThrownBy(() -> returns.open("ORD-1", "OTHER", null))
        .isInstanceOf(ReturnConflictException.class)
        .hasMessageContaining(first.getReturnId());

    returns.recordNotification(first.getReturnId(), "RETURN_EXPIRED", null, null);
    assertThat(returns.open("ORD-1", "OTHER", null).getReturnId()).isNotEqualTo(first.getReturnId());
  }

  @Test
  void noReturnAfterTheWindowClosed() {
    ReturnService closedWindow = new ReturnService(repository, orders, inventory, properties(Duration.ZERO), giftCards,
        supportSteps);
    assertThatThrownBy(() -> closedWindow.open("ORD-1", "CHANGED_MIND", null))
        .isInstanceOf(ReturnConflictException.class)
        .hasMessageContaining("return window");
  }

  @Test
  void theGiftCardPartOfARefundGoesBackOnTheGiftCard() {
    String code = giftCards.issue(50, null).getCode();
    orders.register("ORD-GC", 1L, "api", "ana@example.com", "STANDARD", 120.0);
    giftCards.redeem("ORD-GC", code, new BigDecimal("120.00")); // 50 by gift card, 70 by card
    inventory.reserve("ORD-GC", 1, "MOUSE", 1);
    inventory.commit("ORD-GC");
    orders.recordNotification("ORD-GC", "ORDER_COMPLETED", null);
    String id = returns.open("ORD-GC", "CHANGED_MIND", null).getReturnId();

    ReturnService.Refund refund = returns.refund(id);
    assertThat(returns.refund(id)).isEqualTo(refund); // retried job: nothing credited twice
    assertThat(refund.amount()).isEqualByComparingTo("120.00");
    assertThat(refund.giftCardRefund()).isEqualByComparingTo("50.00");
    assertThat(giftCards.giftCard(code).balance()).isEqualByComparingTo("50.00");
    assertThat(returns.get(id).getGiftCardRefund()).isEqualByComparingTo("50.00");
  }

  @Test
  void acceptedReturnIsRefundedAndRestockedExactlyOnce() {
    String id = returns.open("ORD-1", "CHANGED_MIND", null).getReturnId();
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(8);

    String label = returns.recordLabel(id, "RL-1");
    assertThat(returns.recordLabel(id, "RL-2")).isEqualTo(label); // retried job
    returns.recordNotification(id, "RETURN_LABEL", null, null);
    assertThat(returns.get(id).getStatus()).isEqualTo(ReturnStatus.AWAITING_ITEM);

    returns.markItemReceived(id);
    assertThat(returns.get(id).getStatus()).isEqualTo(ReturnStatus.INSPECTING);

    ReturnService.Refund refund = returns.refund(id);
    assertThat(returns.refund(id)).isEqualTo(refund); // retried job: no second refund
    assertThat(refund.amount()).isEqualByComparingTo(new BigDecimal("120.00"));
    assertThat(refund.giftCardRefund()).isEqualByComparingTo("0"); // paid by card only

    assertThat(returns.restockReturnedItems(id)).isEqualTo(Map.of("MOUSE", 2));
    assertThat(returns.restockReturnedItems(id)).isEmpty(); // retried job: no second restock
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(10);

    returns.recordNotification(id, "RETURN_REFUNDED", "AS_NEW", "");
    returns.recordNotification(id, "RETURN_LABEL", null, null); // late duplicate can't go back
    ReturnEntity done = returns.get(id);
    assertThat(done.getStatus()).isEqualTo(ReturnStatus.REFUNDED);
    assertThat(done.getCondition()).isEqualTo("AS_NEW");
    assertThat(done.getInspectionNote()).isNull();
    assertThat(done.isRestocked()).isTrue();
  }

  @Test
  void itemReceivedOnlyCountsWhileWaitingForTheParcel() {
    String id = returns.open("ORD-1", "DAMAGED", null).getReturnId();
    returns.markItemReceived(id); // still REQUESTED: no label sent yet
    assertThat(returns.get(id).getStatus()).isEqualTo(ReturnStatus.REQUESTED);
    assertThatThrownBy(() -> returns.requireStatus(id, ReturnStatus.AWAITING_ITEM, "receive"))
        .isInstanceOf(ReturnConflictException.class);
  }

  @Test
  void rejectedReturnKeepsTheInspectionResult() {
    String id = returns.open("ORD-1", "NOT_AS_DESCRIBED", null).getReturnId();
    returns.recordNotification(id, "RETURN_LABEL", null, null);
    returns.markItemReceived(id);
    returns.recordNotification(id, "RETURN_REJECTED", "DAMAGED", "Water damage, not covered");

    ReturnEntity rejected = returns.get(id);
    assertThat(rejected.getStatus()).isEqualTo(ReturnStatus.REJECTED);
    assertThat(rejected.getCondition()).isEqualTo("DAMAGED");
    assertThat(rejected.getInspectionNote()).isEqualTo("Water damage, not covered");
    assertThat(rejected.getRefundId()).isNull();
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(8);
    assertThatThrownBy(() -> returns.open("ORD-1", "OTHER", null))
        .isInstanceOf(ReturnConflictException.class);
  }
}
