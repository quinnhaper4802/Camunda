package com.example.orders.suppliers;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.suppliers.SupplierScorecard.Card;
import com.example.orders.suppliers.SupplierScorecard.Score;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({QuoteService.class, SupplierScorecard.class})
class SupplierScorecardTest {

  @Autowired private QuoteService quotes;
  @Autowired private SupplierScorecard scorecard;

  private void ask(String rfqId, int quantity) {
    quotes.open(rfqId, "SKU-1", quantity, 2);
    Supplier.ids().forEach(s -> quotes.request(rfqId, s));
  }

  private void answer(String rfqId, String supplier, String price, int leadSeconds) {
    quotes.answer(rfqId, supplier, new BigDecimal(price), Duration.ofSeconds(leadSeconds));
  }

  private Score score(Card card, String supplier) {
    return card.suppliers().stream().filter(s -> s.supplier().equals(supplier)).findFirst().orElseThrow();
  }

  @Test
  void comparesTimeAndPriceWithinEachRequest() {
    ask("RFQ-1", 10);
    answer("RFQ-1", "ACME", "10.00", 20);
    answer("RFQ-1", "BOLT", "12.00", 8);
    quotes.collect("RFQ-1");
    quotes.accept("RFQ-1", "BOLT", "FASTEST", "customers wait");
    answer("RFQ-1", "CARGO", "8.50", 30); // too late: its price must not count as the lowest
    ask("RFQ-2", 5);
    answer("RFQ-2", "ACME", "20.00", 40);
    quotes.collect("RFQ-2");
    quotes.accept("RFQ-2", "ACME", "CHEAPEST", "only one");

    Card card = scorecard.card(30);
    assertThat(card.requests()).isEqualTo(2);
    assertThat(card.ordered()).isEqualTo(2);
    assertThat(card.spent()).isEqualByComparingTo("220");
    assertThat(card.paidForSpeed()).as("12 instead of 10, ten times").isEqualByComparingTo("20");

    Score acme = score(card, "ACME");
    assertThat(acme.onTime()).isEqualTo(100.0);
    assertThat(acme.abovePercent()).isZero();
    assertThat(acme.leadTimeSeconds()).isEqualTo(30);
    assertThat(acme.won()).isOne();
    Score bolt = score(card, "BOLT");
    assertThat(bolt.onTime()).isEqualTo(50.0);
    assertThat(bolt.noAnswer()).isOne();
    assertThat(bolt.abovePercent()).isEqualTo(20.0);
    assertThat(bolt.spent()).isEqualByComparingTo("120");
    Score cargo = score(card, "CARGO");
    assertThat(cargo.late()).isOne();
    assertThat(cargo.onTime()).isZero();
    assertThat(cargo.abovePercent()).isNull();
    assertThat(cargo.medianAnswerMillis()).as("late answers have a time too").isNotNull();
  }

  @Test
  void openRequestsDoNotCountYetAndNoAnswerIsNoOrder() {
    ask("RFQ-1", 10);
    assertThat(scorecard.card(30).requests()).isZero();
    quotes.collect("RFQ-1");
    quotes.noQuote("RFQ-1");
    Card card = scorecard.card(30);
    assertThat(card.withoutQuote()).isOne();
    assertThat(card.ordered()).isZero();
    assertThat(card.suppliers()).hasSize(3).allMatch(s -> s.asked() == 1 && s.noAnswer() == 1);
  }

  @Test
  void withoutRequestsEverySupplierIsListedWithoutNumbers() {
    assertThat(scorecard.card(1).suppliers()).extracting(Score::supplier).containsExactly("ACME", "BOLT", "CARGO");
    assertThat(scorecard.card(1).suppliers()).allMatch(s -> s.onTime() == null && s.medianAnswerMillis() == null);
  }
}
