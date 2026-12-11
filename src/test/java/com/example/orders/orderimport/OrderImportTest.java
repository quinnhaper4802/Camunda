package com.example.orders.orderimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.model.OrderItem;
import com.example.orders.model.OrderRequest;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.orderimport.OrderImport.Report;
import com.example.orders.orderimport.OrderImport.State;
import com.example.orders.process.OrderPlacement;
import com.example.orders.promotions.InvalidPromoCodeException;
import jakarta.validation.Validation;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OrderImportTest {

  private final OrderPlacement placement = mock(OrderPlacement.class);
  private final OrderService orders = mock(OrderService.class);
  private final InventoryService inventory = mock(InventoryService.class);
  private final Map<String, OrderEntity> placed = new HashMap<>();
  private OrderImport orderImport;

  @BeforeEach
  void setUp() {
    when(inventory.products()).thenReturn(List.of(new ProductView("SKU-1", "Mouse", 3, 0, 1, 5, false, "OK", 0)));
    when(orders.get(anyString())).thenAnswer(i -> {
      OrderEntity o = placed.get(i.<String>getArgument(0));
      if (o == null) {
        throw new OrderNotFoundException(i.getArgument(0));
      }
      return o;
    });
    when(placement.place(any(), any(), any())).thenAnswer(i -> {
      OrderRequest r = i.getArgument(2);
      OrderEntity o = new OrderEntity(i.getArgument(0), i.getArgument(1), r.customerEmail(), "STANDARD", BigDecimal.TEN);
      org.springframework.test.util.ReflectionTestUtils.setField(o, "processInstanceKey", 7L);
      placed.put(i.getArgument(0), o);
      return o;
    });
    orderImport = new OrderImport(placement, orders, inventory, Validation.buildDefaultValidatorFactory().getValidator());
  }

  private static byte[] csv(String... lines) {
    return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void aRowBecomesAnOrder() {
    Report report = orderImport.place(csv("Customer E-mail,amount,items,Tier,country,express,address",
        "ana@example.com,49.90,SKU-1:2 | SKU-1,vip,at,Yes,\"Ring 1, Wien\""));
    assertThat(report.placed()).isOne();
    ArgumentCaptor<OrderRequest> request = ArgumentCaptor.forClass(OrderRequest.class);
    verify(placement).place(argThat(id -> id.matches("ORD-[0-9A-F]{10}")), eq("import"), request.capture());
    OrderRequest r = request.getValue();
    assertThat(r.customerTier()).isEqualTo("VIP");
    assertThat(r.amount()).isEqualTo(49.9);
    assertThat(r.items()).containsExactly(new OrderItem("SKU-1", 2), new OrderItem("SKU-1", 1));
    assertThat(r.shippingCountry()).isEqualTo("AT");
    assertThat(r.expressShipping()).isTrue();
    assertThat(r.shippingAddress()).isEqualTo("Ring 1, Wien");
  }

  @Test
  void oneWrongRowStopsAll() {
    doThrow(new InvalidPromoCodeException("Unknown promo code")).when(placement).check(argThat(r -> r != null && "NOPE".equals(r.promoCode())));
    Report report = orderImport.place(csv("email,amount,items,promoCode,express", "ana@example.com,10,SKU-1,,",
        "not-an-email,ten,SKU-1:x,,maybe", "", "ben@example.com,10,SKU-1,NOPE,no", "cia@example.com,10,,,no,extra"));
    assertThat(report.invalid()).isEqualTo(3);
    assertThat(report.ready()).isOne();
    assertThat(report.results()).extracting(OrderImport.RowResult::line).containsExactly(2, 3, 5, 6);
    assertThat(report.results().get(1).problems()).anyMatch(p -> p.startsWith("customerEmail")).anyMatch(p -> p.contains("\"ten\""))
        .anyMatch(p -> p.contains("SKU-1:x")).anyMatch(p -> p.contains("maybe"));
    assertThat(report.results().get(2).problems()).containsExactly("promoCode: Unknown promo code");
    assertThat(report.results().get(3).problems()).anyMatch(p -> p.startsWith("More fields"));
    verify(placement, never()).place(any(), any(), any());
  }

  @Test
  void theSameFileTwicePlacesNothingTwice() {
    String file = "email,amount,items\nana@example.com,10,SKU-1\nana@example.com,10,SKU-1";
    assertThat(orderImport.place(file.getBytes(StandardCharsets.UTF_8)).placed()).isEqualTo(2); // two equal rows are two orders
    Report again = orderImport.place(("\uFEFF" + file.replace("\n", "\r\n") + "\r\n").getBytes(StandardCharsets.UTF_8));
    assertThat(again.alreadyImported()).isEqualTo(2);
    verify(placement, times(2)).place(any(), any(), any());
    assertThat(orderImport.check((file.replace("items", "items,batch")).getBytes(StandardCharsets.UTF_8)).ready()).isEqualTo(2);
  }

  @Test
  void whenCamundaStopsTheRestIsPlacedByTheNextTry() {
    byte[] file = csv("email,amount,items", "ana@example.com,10,SKU-1", "ben@example.com,10,SKU-1", "cia@example.com,10,SKU-1");
    doThrow(new IllegalStateException("UNAVAILABLE")).when(placement).place(any(), any(), argThat(r -> r != null && r.customerEmail().startsWith("ben")));
    Report first = orderImport.place(file);
    assertThat(first.results()).extracting(OrderImport.RowResult::state).containsExactly(State.PLACED, State.FAILED, State.FAILED);

    // ben's order was saved, but has no instance: it is still to do
    String ben = first.results().get(1).orderId();
    placed.put(ben, new OrderEntity(ben, "import", "ben@example.com", "STANDARD", BigDecimal.TEN));
    assertThat(orderImport.check(file).results()).extracting(OrderImport.RowResult::state)
        .containsExactly(State.ALREADY_IMPORTED, State.READY, State.READY);
  }

  @Test
  void semicolonsDecimalCommasAndOldExcelFiles() {
    byte[] file = "email;amount;items;address\nana@example.com;49,90;SKU-1:2;Müllerstraße 1".getBytes(Charset.forName("windows-1252"));
    assertThat(orderImport.check(file).results()).singleElement().extracting(OrderImport.RowResult::amount).isEqualTo(49.9);
    orderImport.place(file);
    verify(placement).place(any(), any(), argThat(r -> "Müllerstraße 1".equals(r.shippingAddress())));
    assertThat(orderImport.check(csv("email,amount,items", "ana@example.com,\"1,234\",SKU-1")).invalid()).isOne();
  }

  @Test
  void stockIsOnlyAWarning() {
    Report report = orderImport.check(csv("email,amount,items", "ana@example.com,10,SKU-1:4|NOPE"));
    assertThat(report.ready()).isOne();
    assertThat(report.results().get(0).warnings()).hasSize(2);
  }

  @Test
  void filesThatCannotBeRead() {
    assertThatThrownBy(() -> orderImport.check(csv("email,amount,items"))).hasMessageContaining("at least one order");
    assertThatThrownBy(() -> orderImport.check(csv("email,amount", "a@b.com,1"))).hasMessageContaining("items is missing");
    assertThatThrownBy(() -> orderImport.check(csv("email,amount,items,colour", "a@b.com,1,SKU-1,red"))).hasMessageContaining("colour");
    assertThatThrownBy(() -> orderImport.check(csv("email,amount,items,E-Mail", "a@b.com,1,SKU-1,x"))).hasMessageContaining("twice");
    assertThatThrownBy(() -> orderImport.check(new byte[] {'P', 'K', 3, 4, 0, 0})).hasMessageContaining("not a CSV");
    String[] many = new String[OrderImport.MAX_ROWS + 2];
    java.util.Arrays.fill(many, "a@b.com,1,SKU-1");
    many[0] = "email,amount,items";
    assertThatThrownBy(() -> orderImport.check(csv(many))).hasMessageContaining("201 orders");
  }
}
