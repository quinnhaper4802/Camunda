package com.example.orders.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.config.AppProperties;
import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.recall.RecallService.Notice;
import com.example.orders.recall.RecallService.RecallView;
import com.example.orders.returns.ReturnService;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** Recall rules and the idempotent steps of recall-process, against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, InventoryService.class, ReturnService.class, RecallService.class,
    com.example.orders.giftcards.GiftCardService.class,
    RecallServiceTest.Config.class})
class RecallServiceTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      // Return window 0: a normal return is always too late, a recall return still opens
      return new AppProperties(null, null, null, null,
          new AppProperties.Returns(Duration.ZERO, Duration.ofDays(14)), null, null, null, null);
    }
  }

  @Autowired private RecallService recalls;
  @Autowired private OrderService orders;
  @Autowired private InventoryService inventory;
  @Autowired private ReturnService returns;

  @BeforeEach
  void products() {
    inventory.save("KETTLE", "Kettle", 10, 0, 0);
    inventory.save("MOUSE", "Mouse", 10, 0, 0);
  }

  private void deliver(String orderId, String sku) {
    orders.register(orderId, 1L, "api", orderId.toLowerCase() + "@example.com", "STANDARD", 60.0);
    inventory.reserve(orderId, 1, sku, 1);
    inventory.commit(orderId);
    orders.recordNotification(orderId, "ORDER_COMPLETED", null);
  }

  @Test
  void aProductCanBeRecalledOnce() {
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");

    assertThat(recall.getStatus()).isEqualTo(RecallEntity.IN_PROGRESS);
    assertThat(recall.getProductName()).isEqualTo("Kettle");
    assertThat(inventory.product("KETTLE").status()).isEqualTo("RECALLED");
    assertThatThrownBy(() -> recalls.create("KETTLE", "Again"))
        .isInstanceOf(RecallConflictException.class);
    assertThatThrownBy(() -> recalls.create("NOPE", "Unknown"))
        .isInstanceOf(ProductNotFoundException.class);
  }

  @Test
  void anAbortedRecallCanBeRequestedAgain() {
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");
    recalls.abort(recall.getRecallId()); // e.g. Camunda was unreachable

    assertThat(inventory.product("KETTLE").status()).isNotEqualTo("RECALLED");
    assertThat(recalls.create("KETTLE", "Lid comes loose").getRecallId()).isNotEqualTo(recall.getRecallId());
  }

  @Test
  void quarantineTakesTheShelfStockOnce() {
    inventory.reserve("ORD-HELD", 1, "KETTLE", 3); // a running order holds 3
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");

    assertThat(recalls.quarantine(recall.getRecallId())).isEqualTo(7);
    assertThat(recalls.quarantine(recall.getRecallId())).isEqualTo(7); // retried job: same answer
    assertThat(inventory.product("KETTLE").stock()).isZero();
    assertThat(inventory.product("KETTLE").quarantined()).isEqualTo(7);

    inventory.release("ORD-HELD"); // the signal stopped the order: its units go to quarantine too
    assertThat(inventory.product("KETTLE").stock()).isZero();
    assertThat(inventory.product("KETTLE").quarantined()).isEqualTo(10);
  }

  @Test
  void onlyDeliveredOrdersWithTheSkuGetANotice() {
    deliver("ORD-1", "KETTLE");
    deliver("ORD-2", "MOUSE");
    orders.register("ORD-3", 3L, "api", "c@example.com", "STANDARD", 60.0); // shipped, not delivered
    inventory.reserve("ORD-3", 1, "KETTLE", 1);
    inventory.commit("ORD-3");
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");

    assertThat(recalls.deliveredOrders(recall.getRecallId())).containsExactly("ORD-1");
    assertThat(recalls.recall(recall.getRecallId()).deliveredOrders()).isEqualTo(1);
  }

  @Test
  void noticeOpensOneFreeReturnEvenAfterTheReturnWindow() {
    deliver("ORD-1", "KETTLE");
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");

    Notice first = recalls.notifyCustomer(recall.getRecallId(), "ORD-1");
    Notice retry = recalls.notifyCustomer(recall.getRecallId(), "ORD-1");

    assertThat(first.freeReturn()).isNotNull();
    assertThat(first.freeReturn().getReason()).isEqualTo(ReturnService.RECALL_REASON);
    assertThat(retry.freeReturn().getReturnId()).isEqualTo(first.freeReturn().getReturnId());
    assertThat(returns.forOrder("ORD-1")).hasSize(1);
    RecallView view = recalls.recall(recall.getRecallId());
    assertThat(view.notices()).hasSize(1);
    assertThat(view.notices().get(0).returnId()).isEqualTo(first.freeReturn().getReturnId());
    assertThat(view.notices().get(0).returnStatus()).isEqualTo("REQUESTED");
  }

  @Test
  void stoppedOrdersAndClosingShowInTheView() {
    orders.register("ORD-RUN", 4L, "api", "d@example.com", "STANDARD", 60.0);
    RecallEntity recall = recalls.create("KETTLE", "Lid comes loose");
    orders.recordRecall("ORD-RUN", "KETTLE");
    orders.recordNotification("ORD-RUN", "ORDER_RECALLED", null);
    recalls.close(recall.getRecallId());

    RecallView view = recalls.recall(recall.getRecallId());
    assertThat(view.stoppedOrders()).containsExactly("ORD-RUN");
    assertThat(view.status()).isEqualTo(RecallEntity.COMPLETED);
    assertThat(view.completedAt()).isNotNull();
    assertThat(orders.get("ORD-RUN").getStatus().isFinal()).isTrue();
  }
}
