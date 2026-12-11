package com.example.orders.customers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.example.orders.customers.CustomerService.Customer;
import com.example.orders.giftcards.GiftCardEntity;
import com.example.orders.notifications.NotificationEntity;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.process.OrderProcessService;
import com.example.orders.process.ProcessStatus;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.subscriptions.SubscriptionEntity;
import com.example.orders.support.SupportCaseEntity;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

/** One customer's orders, returns, cases, subscriptions and messages, against an in-memory H2 database. */
@DataJpaTest
@Import({OrderService.class, CustomerService.class})
class CustomerServiceTest {

  @Autowired private OrderService orders;
  @Autowired private CustomerService customers;
  @Autowired private TestEntityManager db;
  @MockitoBean private OrderProcessService process;

  /** The entities' constructors are for their own package. */
  private <T> T save(Class<T> type, Object... args) throws Exception {
    Constructor<?> c = Arrays.stream(type.getDeclaredConstructors())
        .filter(x -> x.getParameterCount() == args.length).findFirst().orElseThrow();
    c.setAccessible(true);
    return db.persist(type.cast(c.newInstance(args)));
  }

  @BeforeEach
  void data() throws Exception {
    orders.register("ORD-1", 1L, "api", "ana@example.com", "STANDARD", 10.0);
    orders.recordNotification("ORD-1", "ORDER_COMPLETED", null);
    orders.register("ORD-2", 2L, "api", "Ana@Example.com", "VIP", 20.5);
    orders.register("ORD-3", 3L, "api", "a_b@example.com", "STANDARD", 30.0);

    ReturnEntity done = save(ReturnEntity.class, "RET-1", "ORD-1", "DAMAGED", null);
    ReflectionTestUtils.setField(done, "status", ReturnStatus.REFUNDED);
    ReflectionTestUtils.setField(done, "refundAmount", new BigDecimal("4.00"));
    save(ReturnEntity.class, "RET-2", "ORD-1", "OTHER", null);
    save(ReturnEntity.class, "RET-3", "ORD-3", "OTHER", null);
    save(SupportCaseEntity.class, "CASE-1", "ORD-2", "ana@example.com", "OTHER", "Where is it?");
    save(SubscriptionEntity.class, "SUB-1", "ana@example.com", "VIP", "[]", BigDecimal.TEN, "CARD", "P30D", null);
    save(SubscriptionEntity.class, "SUB-2", "only@example.com", "VIP", "[]", BigDecimal.TEN, "CARD", "P30D", null);
    save(GiftCardEntity.class, "GC-1", new BigDecimal("25.00"), "ANA@example.com");
    save(NotificationEntity.class, "N-1", 11L, "ORDER", "ORD-1", "ana@example.com", "ORDER_COMPLETED", "Hello",
        "notify-customer", 1L, "Notify");
    db.flush();
    db.clear();

    when(process.status(any(), eq(false))).thenReturn(new ProcessStatus(true, "ACTIVE", true,
        List.of(new ProcessStatus.Step("order-process", "a", "Wait for delivery", "RECEIVE_TASK"),
            new ProcessStatus.Step("order-process", "b", null, "SERVICE_TASK")), List.of(), null, null));
  }

  @Test
  void theSameAddressInAnyCaseIsOneCustomer() {
    Customer ana = customers.get(" ANA@example.com ");
    assertThat(ana.email()).isEqualTo("ana@example.com");
    assertThat(ana.tier()).isEqualTo("VIP"); // of the latest order
    assertThat(ana.totals()).isEqualTo(new CustomerService.Totals(2, 1, 1, 0, new BigDecimal("10.00"),
        new BigDecimal("4.00"), 2, 1, 1, new BigDecimal("25.00")));
    assertThat(ana.firstOrderAt()).isBeforeOrEqualTo(ana.lastOrderAt());
  }

  @Test
  void runningOrdersSayWhereTheyAreInCamunda() {
    Customer ana = customers.get("ana@example.com");
    assertThat(ana.moreRunning()).isZero();
    assertThat(ana.running()).singleElement().satisfies(r -> {
      assertThat(r.orderId()).isEqualTo("ORD-2");
      assertThat(r.steps()).containsExactly("Wait for delivery", "b");
      assertThat(r.incident()).isTrue();
    });
  }

  @Test
  void onlyWhatIsNotFinishedIsOpenAndTheHistoryHasEverything() {
    Customer ana = customers.get("ana@example.com");
    assertThat(ana.open()).extracting(CustomerService.Open::id).containsExactly("CASE-1", "RET-2", "SUB-1");
    assertThat(ana.history()).extracting(e -> e.id() + " " + e.what()).contains("ORD-1 PLACED",
        "ORD-1 " + OrderStatus.COMPLETED, "ORD-2 PLACED", "RET-1 REFUNDED", "CASE-1 OPENED", "SUB-1 STARTED",
        "ORD-1 ORDER_COMPLETED").doesNotContain("ORD-3 PLACED", "RET-3 REQUESTED");
    assertThat(ana.history()).extracting(CustomerService.Event::at)
        .isSortedAccordingTo(java.util.Comparator.reverseOrder());
  }

  @Test
  void customersAreFoundByPartOfTheirAddress() {
    assertThat(customers.search("ANA", 10)).singleElement().satisfies(c -> {
      assertThat(c.email()).isEqualTo("ana@example.com");
      assertThat(c.orders()).isEqualTo(2);
      assertThat(c.running()).isEqualTo(1);
      assertThat(c.spent()).isEqualByComparingTo("10");
    });
    assertThat(customers.search("a_b", 10)).extracting(CustomerService.Summary::email)
        .containsExactly("a_b@example.com");
    assertThat(customers.search("%", 10)).isEmpty();
    assertThat(customers.search(null, 10)).hasSize(2);
    assertThat(customers.search("", 1)).hasSize(1);
  }

  @Test
  void aSubscriberWithoutOrdersIsACustomerAndAnUnknownAddressIsNot() {
    Customer only = customers.get("only@example.com");
    assertThat(only.totals().orders()).isZero();
    assertThat(only.firstOrderAt()).isNull();
    assertThat(only.open()).extracting(CustomerService.Open::id).containsExactly("SUB-2");
    assertThatThrownBy(() -> customers.get("nobody@example.com")).isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("404");
  }
}
