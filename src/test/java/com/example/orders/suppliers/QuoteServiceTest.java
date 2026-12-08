package com.example.orders.suppliers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.suppliers.QuoteService.Quote;
import com.example.orders.suppliers.QuoteService.QuoteView;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Request-for-quotes rules against an in-memory H2 database. */
@DataJpaTest
@Import(QuoteService.class)
class QuoteServiceTest {

  @Autowired private QuoteService quotes;

  @BeforeEach
  void openRequest() {
    quotes.open("RFQ-1", "MOUSE", 10, 2);
    quotes.request("RFQ-1", "ACME");
    quotes.request("RFQ-1", "BOLT");
    quotes.request("RFQ-1", "CARGO");
  }

  private static BigDecimal eur(String value) {
    return new BigDecimal(value);
  }

  private List<String> statuses() {
    return quotes.rfq("RFQ-1").quotes().stream().map(QuoteView::status).toList(); // sorted by supplier
  }

  @Test
  void aSupplierIsAskedOnceEvenWhenTheJobIsRetried() {
    assertThat(quotes.request("RFQ-1", "ACME")).isFalse();
    assertThat(quotes.open("RFQ-1", "MOUSE", 99, 3).getQuantity()).isEqualTo(10); // retried "Plan restock"
    assertThat(statuses()).containsExactly("REQUESTED", "REQUESTED", "REQUESTED");
  }

  @Test
  void anAnswerInTimeCountsAndASecondAnswerIsRefused() {
    assertThat(quotes.answer("RFQ-1", "acme", eur("5"), Duration.ofSeconds(20)).onTime()).isTrue();

    assertThatThrownBy(() -> quotes.answer("RFQ-1", "ACME", eur("4"), Duration.ofSeconds(20)))
        .isInstanceOf(QuoteConflictException.class);
    QuoteView acme = quotes.rfq("RFQ-1").quotes().get(0);
    assertThat(acme.status()).isEqualTo("ANSWERED");
    assertThat(acme.total()).isEqualByComparingTo("50.00");
  }

  @Test
  void collectingClosesTheRequestAndLaterAnswersAreKeptButNotUsed() {
    quotes.answer("RFQ-1", "ACME", eur("5.00"), Duration.ofSeconds(20));
    quotes.answer("RFQ-1", "BOLT", eur("6.00"), Duration.ofSeconds(8));

    List<Quote> collected = quotes.collect("RFQ-1");
    boolean cargoOnTime = quotes.answer("RFQ-1", "CARGO", eur("4.00"), Duration.ofSeconds(30)).onTime();

    assertThat(collected).extracting(Quote::supplier).containsExactly("ACME", "BOLT");
    assertThat(collected.get(1).total()).isEqualByComparingTo("60.00");
    assertThat(collected.get(1).leadTime()).isEqualTo("PT8S");
    assertThat(cargoOnTime).isFalse();
    assertThat(statuses()).containsExactly("ANSWERED", "ANSWERED", "LATE");
    assertThat(quotes.collect("RFQ-1")).hasSize(2); // retried job: same quotes, the late one still left out
    assertThat(quotes.rfq("RFQ-1").status()).isEqualTo(RfqEntity.CLOSED);
  }

  @Test
  void theChosenQuoteGetsThePurchaseOrderOnce() {
    quotes.answer("RFQ-1", "ACME", eur("5.00"), Duration.ofSeconds(20));
    quotes.answer("RFQ-1", "BOLT", eur("6.00"), Duration.ofSeconds(8));
    quotes.collect("RFQ-1");

    String po = quotes.accept("RFQ-1", "BOLT", "FASTEST", "Customers are waiting");
    String again = quotes.accept("RFQ-1", "ACME", "CHEAPEST", "retry must not change it");

    assertThat(again).isEqualTo(po).startsWith("PO-");
    assertThat(quotes.rfq("RFQ-1").chosenSupplier()).isEqualTo("BOLT");
    assertThat(quotes.rfq("RFQ-1").status()).isEqualTo(RfqEntity.ORDERED);
    assertThat(statuses()).containsExactly("NOT_CHOSEN", "ACCEPTED", "NO_ANSWER");
  }

  @Test
  void unknownRequestOrSupplierIsNotFound() {
    assertThatThrownBy(() -> quotes.answer("RFQ-NOPE", "ACME", eur("1"), Duration.ofSeconds(1)))
        .isInstanceOf(RfqNotFoundException.class);
    assertThatThrownBy(() -> quotes.answer("RFQ-1", "ZED", eur("1"), Duration.ofSeconds(1)))
        .isInstanceOf(RfqNotFoundException.class);
    assertThatThrownBy(() -> quotes.rfq("RFQ-NOPE")).isInstanceOf(RfqNotFoundException.class);
  }

  @Test
  void latestListsNewestFirstAndFiltersBySku() {
    quotes.open("RFQ-2", "KEYBOARD", 5, 2);
    assertThat(quotes.latest(null, 10)).extracting(QuoteService.RfqView::rfqId).contains("RFQ-1", "RFQ-2");
    assertThat(quotes.latest("KEYBOARD", 10)).extracting(QuoteService.RfqView::rfqId).containsExactly("RFQ-2");
    assertThat(quotes.latest("MOUSE", 10).get(0).quotes()).hasSize(3);
  }

  @Test
  void simulatedSuppliersHaveStablePricesAndTheirOwnSpeed() {
    Supplier acme = Supplier.byId("ACME").orElseThrow();
    Supplier bolt = Supplier.byId("bolt").orElseThrow();
    assertThat(acme.unitPrice("SKU-1")).isEqualByComparingTo(acme.unitPrice("SKU-1"));
    assertThat(bolt.unitPrice("SKU-1")).isGreaterThan(acme.unitPrice("SKU-1"));
    assertThat(bolt.leadTime(Duration.ofSeconds(20))).isEqualTo(Duration.ofSeconds(8));
    assertThat(acme.leadTime(Duration.ofSeconds(20))).isEqualTo(Duration.ofSeconds(20));
  }
}
