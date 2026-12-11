package com.example.orders.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.inventory.InventoryService;
import com.example.orders.order.OrderService;
import io.camunda.client.CamundaClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@DataJpaTest
@Import({AlertValues.class, OrderService.class, InventoryService.class})
class AlertValuesTest {

  @Autowired private AlertValues values;
  @Autowired private OrderService orders;
  @Autowired private InventoryService inventory;
  @Autowired private TestEntityManager db;
  @MockitoBean private CamundaClient camunda;

  private void order(String id, String lastMessage) {
    orders.register(id, null, "api", "ana@example.com", "VIP", 10.0);
    if (lastMessage != null) {
      orders.recordNotification(id, lastMessage, null);
    }
  }

  @Test
  void ordersByHowTheyEnded() {
    order("ORD-1", null);
    order("ORD-2", "ORDER_COMPLETED");
    order("ORD-3", "PAYMENT_FAILED");
    order("ORD-4", "ORDER_CANCELLED");
    db.flush();
    assertThat(values.value(AlertRule.RUNNING_ORDERS)).isEqualTo(1);
    assertThat(values.value(AlertRule.ORDERS_FAILED)).isEqualTo(2);
    db.getEntityManager().createNativeQuery("update orders set updated_at = dateadd('HOUR', -2, updated_at) where order_id = 'ORD-3'").executeUpdate();
    assertThat(values.value(AlertRule.ORDERS_FAILED)).as("an hour ago or longer").isEqualTo(1);
  }

  @Test
  void lowProductsAreThoseSomebodyCanReorder() {
    inventory.save("LOW", "Low", 5, 5, 10);
    inventory.save("FINE", "Fine", 6, 5, 10);
    inventory.save("NO-LEVEL", "No level", 0, 0, 10);
    inventory.save("DISCONTINUED", "Discontinued", 0, 5, 0);
    inventory.save("RECALLED", "Recalled", 1, 5, 10);
    inventory.markRecalled("RECALLED");
    db.flush();
    assertThat(values.value(AlertRule.PRODUCTS_LOW)).isEqualTo(1);
  }
}
