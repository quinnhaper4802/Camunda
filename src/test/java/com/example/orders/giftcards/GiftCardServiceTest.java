package com.example.orders.giftcards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.giftcards.GiftCardService.Entry;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Gift card balances and the idempotent steps of "Pay with gift card", against an in-memory H2 database. */
@DataJpaTest
@Import(GiftCardService.class)
class GiftCardServiceTest {

  @Autowired private GiftCardService giftCards;

  private static BigDecimal eur(String value) {
    return new BigDecimal(value);
  }

  private String card(double amount) {
    return giftCards.issue(amount, null).getCode();
  }

  private BigDecimal balance(String code) {
    return giftCards.giftCard(code).balance();
  }

  @Test
  void anIssuedCardHasAReadableCodeAndItsFullValue() {
    var card = giftCards.giftCard(giftCards.issue(50, " mia@example.com ").getCode());

    assertThat(card.code()).matches("GC-[ACDEFGHJKMNPQRTUVWXY34679]{4}-[ACDEFGHJKMNPQRTUVWXY34679]{4}");
    assertThat(card.balance()).isEqualByComparingTo("50");
    assertThat(card.initialAmount()).isEqualByComparingTo("50");
    assertThat(card.recipientEmail()).isEqualTo("mia@example.com");
    assertThat(card.entries()).extracting(Entry::kind).containsExactly(GiftCardEntryEntity.ISSUED);
    assertThat(giftCards.giftCard(card.code().toLowerCase()).code()).isEqualTo(card.code());
    assertThatThrownBy(() -> giftCards.giftCard("GC-NOPE-NOPE")).isInstanceOf(GiftCardNotFoundException.class);
  }

  @Test
  void anOrderCanOnlyNameACardThatExistsAndHasMoney() {
    String code = card(20);

    assertThatCode(() -> giftCards.check(null)).doesNotThrowAnyException();
    assertThatCode(() -> giftCards.check("  ")).doesNotThrowAnyException();
    assertThatCode(() -> giftCards.check(code.toLowerCase())).doesNotThrowAnyException();
    assertThatThrownBy(() -> giftCards.check("GC-NOPE-NOPE")).isInstanceOf(InvalidGiftCardException.class)
        .hasMessageContaining("unknown");

    giftCards.redeem("ORD-1", code, eur("20.00"));
    assertThatThrownBy(() -> giftCards.check(code)).isInstanceOf(InvalidGiftCardException.class)
        .hasMessageContaining("no balance");
  }

  @Test
  void theCardPaysWhatItCanAndARetriedJobTakesNothingMore() {
    String code = card(50);

    assertThat(giftCards.redeem("ORD-1", code, eur("80.00"))).isEqualByComparingTo("50");
    assertThat(giftCards.redeem("ORD-1", code, eur("80.00"))).isEqualByComparingTo("50"); // retried job
    assertThat(balance(code)).isEqualByComparingTo("0");

    String other = card(50);
    assertThat(giftCards.redeem("ORD-2", other, eur("30.00"))).isEqualByComparingTo("30");
    assertThat(balance(other)).isEqualByComparingTo("20");
  }

  @Test
  void withoutAUsableCardNothingIsTaken() {
    assertThat(giftCards.redeem("ORD-1", null, eur("30.00"))).isEqualByComparingTo("0");
    assertThat(giftCards.redeem("ORD-2", "GC-NOPE-NOPE", eur("30.00"))).isEqualByComparingTo("0");
    String code = card(10);
    giftCards.redeem("ORD-3", code, eur("10.00"));
    assertThat(giftCards.redeem("ORD-4", code, eur("10.00"))).isEqualByComparingTo("0"); // empty by now
  }

  @Test
  void compensationGivesTheBalanceBackOnce() {
    String code = card(50);
    giftCards.redeem("ORD-1", code, eur("30.00"));

    assertThat(giftCards.restore("ORD-1")).isEqualByComparingTo("30");
    assertThat(giftCards.restore("ORD-1")).isEqualByComparingTo("30"); // second compensation
    assertThat(balance(code)).isEqualByComparingTo("50");
    assertThat(giftCards.restore("ORD-NO-GIFT-CARD")).isEqualByComparingTo("0");
    assertThat(giftCards.giftCard(code).entries()).extracting(Entry::kind).containsExactly(
        GiftCardEntryEntity.ISSUED, GiftCardEntryEntity.REDEEMED, GiftCardEntryEntity.RESTORED);
  }

  @Test
  void aReturnCreditsAtMostWhatTheCardPaidOnce() {
    String code = card(30);
    giftCards.redeem("ORD-1", code, eur("80.00")); // 30 by gift card, 50 by card

    assertThat(giftCards.creditReturn("ORD-1", eur("80.00"))).isEqualByComparingTo("30");
    assertThat(giftCards.creditReturn("ORD-1", eur("80.00"))).isEqualByComparingTo("30"); // retried job
    assertThat(balance(code)).isEqualByComparingTo("30");
    assertThat(giftCards.creditReturn("ORD-NO-GIFT-CARD", eur("80.00"))).isEqualByComparingTo("0");
  }
}
