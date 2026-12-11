package com.example.orders.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.orders.order.OrderService;
import com.example.orders.search.QuickSearch.Hit;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.search.response.ProcessInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@DataJpaTest
@Import({OrderService.class, QuickSearch.class})
class QuickSearchTest {

  @Autowired private OrderService orders;
  @Autowired private QuickSearch search;
  @Autowired private TestEntityManager db;
  @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS) private CamundaClient camunda;

  @BeforeEach
  void orders() {
    orders.register("ORD-AB12", 2251799800000001L, "api", "Ana@example.com", "VIP", 10.0);
    orders.register("ORD-AB13", 2251799800000002L, "api", "ana@example.com", "VIP", 10.0);
    orders.recordPayment("ORD-AB12", "TX-9_9");
    for (int i = 0; i < 9; i++) {
      orders.register("ORD-MANY" + i, null, "api", "many@example.com", "VIP", 10.0);
    }
    db.flush();
    db.clear();
  }

  private void instance(long key, Long parent, String process) {
    ProcessInstance found = mock(ProcessInstance.class);
    when(found.getParentProcessInstanceKey()).thenReturn(parent);
    when(found.getProcessDefinitionId()).thenReturn(process);
    when(camunda.newProcessInstanceGetRequest(key).send().join()).thenReturn(found);
  }

  @Test
  void idsNumbersAndAddressesAreFoundInAnyCase() {
    assertThat(search.find(" ord-ab12 ")).singleElement()
        .isEqualTo(new Hit("ORDER", "ORD-AB12", "ORD-AB12", "Ana@example.com", "PAID", null));
    assertThat(search.find("tx-9_9")).singleElement().satisfies(h -> {
      assertThat(h.id()).isEqualTo("ORD-AB12");
      assertThat(h.why()).isEqualTo("payment: TX-9_9");
    });
    assertThat(search.find("ana@")).singleElement()
        .isEqualTo(new Hit("CUSTOMER", "ana@example.com", "ana@example.com", "2 orders", null, null));
    assertThat(search.find("x_")).as("_ is not a wildcard").isEmpty();
  }

  @Test
  void eachKindIsLimited() {
    assertThat(search.find("ord-many")).hasSize(QuickSearch.EACH);
  }

  @Test
  void anInstanceKeyFindsTheOrderAlsoThroughTheProcessItCalled() {
    assertThat(search.find("2251799800000002")).singleElement().satisfies(h -> {
      assertThat(h.id()).isEqualTo("ORD-AB13");
      assertThat(h.why()).isEqualTo("process instance 2251799800000002");
    });
    instance(2251799800000077L, 2251799800000002L, "shipping-process");
    assertThat(search.find("2251799800000077")).singleElement().satisfies(h -> {
      assertThat(h.id()).isEqualTo("ORD-AB13");
      assertThat(h.why()).contains("2251799800000077", "shipping-process");
    });
  }

  @Test
  void aNumberThatIsNoInstanceIsSearchedAsText() {
    when(camunda.newProcessInstanceGetRequest(anyLong()).send().join()).thenThrow(new ClientException("404"));
    assertThat(search.find("1234567890")).isEmpty();
    orders.recordShipment("ORD-AB12", "TRK-1234567890");
    db.flush();
    assertThat(search.find("1234567890")).singleElement().extracting(Hit::why).isEqualTo("tracking number: TRK-1234567890");
  }
}
