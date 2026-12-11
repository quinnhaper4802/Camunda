package com.example.orders.receipt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ReservationView;
import com.example.orders.inventory.StockReservationEntity.Status;
import com.example.orders.order.OrderConflictException;
import com.example.orders.order.OrderService;
import com.example.orders.receipt.Receipts.Receipt;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.support.SupportActionEntity;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

@DataJpaTest
@Import({OrderService.class, Receipts.class})
class ReceiptsTest {

  @Autowired private OrderService orders;
  @Autowired private Receipts receipts;
  @Autowired private TestEntityManager db;
  @MockitoBean private InventoryService inventory;

  @BeforeEach
  void order() {
    orders.register("ORD-1", 1L, "api", "<b>ana</b>@example.com", "VIP", 100.0);
    when(inventory.reservations("ORD-1")).thenReturn(List.of(new ReservationView(1, "NO-SUCH-SKU", 2, Status.COMMITTED, null)));
  }

  private static <T> T blank(Class<T> type) throws Exception {
    Constructor<T> c = type.getDeclaredConstructor();
    c.setAccessible(true);
    return BeanUtils.instantiateClass(c);
  }

  private void set(Object entity, Object... fields) {
    for (int i = 0; i < fields.length; i += 2) {
      ReflectionTestUtils.setField(entity, (String) fields[i], fields[i + 1]);
    }
    db.persistAndFlush(entity);
  }

  @Test
  void anOrderThatWasNotPaidHasNoReceipt() {
    assertThatThrownBy(() -> receipts.of("ORD-1")).isInstanceOf(OrderConflictException.class).hasMessageContaining("yet");
  }

  @Test
  void whatWasPaidAndGivenBackAddsUp() throws Exception {
    orders.recordPricing("ORD-1", new BigDecimal("10"), new BigDecimal("90"), null, null, "10% off");
    orders.recordGiftCard("ORD-1", "GC-1", new BigDecimal("20"), false);
    orders.recordPayment("ORD-1", "TX-1");
    set(blank(ReturnEntity.class), "returnId", "RET-1", "orderId", "ORD-1", "reason", "OTHER", "status",
        ReturnStatus.REFUNDED, "refundAmount", new BigDecimal("30"), "refundId", "RF-1");
    set(blank(SupportActionEntity.class), "actionId", "A-1", "caseId", "CASE-1", "orderId", "ORD-1", "kind", "REFUND",
        "status", "DONE", "amount", new BigDecimal("5.5"), "createdAt", Instant.now(), "finishedAt", Instant.now().plusSeconds(5));
    set(blank(SupportActionEntity.class), "actionId", "A-2", "caseId", "CASE-1", "orderId", "ORD-1", "kind", "GIFT_CARD",
        "status", "DONE", "amount", new BigDecimal("7"), "createdAt", Instant.now());

    Receipt r = receipts.of("ORD-1");
    assertThat(r.total()).isEqualByComparingTo("90");
    assertThat(r.byGiftCard()).isEqualByComparingTo("20");
    assertThat(r.byCard()).isEqualByComparingTo("70");
    assertThat(r.refunds()).extracting(Receipts.Refund::what).containsExactly("Return RET-1", "Support case CASE-1");
    assertThat(r.kept()).isEqualByComparingTo("54.50");
    assertThat(r.lines()).singleElement().extracting(Receipts.Line::name).isEqualTo("NO-SUCH-SKU");
  }

  @Test
  void aCancelledOrderGotEverythingBack() {
    orders.recordPayment("ORD-1", "TX-1");
    orders.recordRefund("ORD-1", "RF-9");
    Receipt r = receipts.of("ORD-1");
    assertThat(r.refunds()).singleElement().extracting(Receipts.Refund::reference).isEqualTo("RF-9");
    assertThat(r.kept()).isZero();
  }

  @Test
  void thePageShowsCustomerTextAsText() {
    orders.recordPayment("ORD-1", "TX-1");
    String html = Receipts.html(receipts.of("ORD-1"), ZoneId.of("UTC"));
    assertThat(html).contains("&lt;b&gt;ana&lt;/b&gt;@example.com", "Paid by card, TX-1", "100.00").doesNotContain("<b>ana");
  }
}
