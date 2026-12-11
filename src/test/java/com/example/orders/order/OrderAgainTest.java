package com.example.orders.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.inventory.InventoryService.ReservationView;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.inventory.StockReservationEntity.Status;
import com.example.orders.model.OrderItem;
import com.example.orders.order.OrderAgain.Draft;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(OrderService.class)
class OrderAgainTest {

  @Autowired private OrderService orders;
  private final InventoryService inventory = mock(InventoryService.class);

  @BeforeEach
  void order() {
    orders.register("ORD-1", 1L, "api", "ana@example.com", "VIP", 80.0);
    product("SKU-1", 10, 5, "OK");
    product("SKU-2", 3, 5, "LOW");
    product("SKU-3", 0, 0, "DISCONTINUED");
    product("SKU-R", 9, 5, "RECALLED");
    when(inventory.product("SKU-GONE")).thenThrow(new ProductNotFoundException("SKU-GONE"));
  }

  private void product(String sku, int stock, int reorderQuantity, String status) {
    when(inventory.product(sku)).thenReturn(new ProductView(sku, sku, stock, 0, 2, reorderQuantity, false, status, 0));
  }

  private Draft draft(Object... skuAndQuantity) {
    var lines = new java.util.ArrayList<ReservationView>();
    for (int i = 0; i < skuAndQuantity.length; i += 2) {
      lines.add(new ReservationView(i / 2 + 1, (String) skuAndQuantity[i], (Integer) skuAndQuantity[i + 1], Status.COMMITTED, null));
    }
    when(inventory.reservations("ORD-1")).thenReturn(lines);
    return new OrderAgain(orders, inventory).of("ORD-1");
  }

  @Test
  void copiesCustomerItemsAndDelivery() {
    orders.recordShippingRequest("ORD-1", "FR", true);
    orders.recordShippingAddress("ORD-1", "1 Rue A, Paris");
    Draft d = draft("SKU-1", 2);
    assertThat(d.customerEmail()).isEqualTo("ana@example.com");
    assertThat(d.customerTier()).isEqualTo("VIP");
    assertThat(d.amount()).isEqualByComparingTo("80");
    assertThat(d.items()).containsExactly(new OrderItem("SKU-1", 2));
    assertThat(d.shippingCountry()).isEqualTo("FR");
    assertThat(d.expressShipping()).isTrue();
    assertThat(d.shippingAddress()).isEqualTo("1 Rue A, Paris");
    assertThat(d.notes()).isEmpty();
  }

  @Test
  void leavesOutWhatCannotBeOrderedAndSaysSo() {
    Draft d = draft("SKU-R", 1, "SKU-1", 1, "SKU-GONE", 4);
    assertThat(d.items()).containsExactly(new OrderItem("SKU-1", 1));
    assertThat(d.notes()).hasSize(3).anyMatch(n -> n.contains("SKU-R was recalled"))
        .anyMatch(n -> n.contains("SKU-GONE is not a product")).anyMatch(n -> n.contains("Check the amount"));
  }

  @Test
  void countsTheSameProductOnTwoLinesTogether() {
    Draft d = draft("SKU-2", 2, "SKU-2", 2, "SKU-3", 1);
    assertThat(d.items()).hasSize(3);
    assertThat(d.notes()).containsExactly("SKU-2: 4 wanted, 3 in stock; the order would wait for a restock.",
        "SKU-3: 1 wanted, none in stock and no more will come.");
  }

  @Test
  void codesAreNotCopied() {
    orders.recordPricing("ORD-1", new BigDecimal("8"), new BigDecimal("72"), "WELCOME10", "APPLIED", null);
    orders.recordGiftCard("ORD-1", "GC-1", new BigDecimal("5"), false);
    assertThat(draft("SKU-1", 1).notes()).hasSize(2).anyMatch(n -> n.contains("WELCOME10")).anyMatch(n -> n.contains("GC-1"));
  }

  @Test
  void anOrderWithoutItemsCannotBeCopied() {
    assertThatThrownBy(() -> draft()).isInstanceOf(OrderConflictException.class);
    assertThatThrownBy(() -> new OrderAgain(orders, inventory).of("ORD-NOPE")).isInstanceOf(OrderNotFoundException.class);
  }
}
