package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.DeliveryForecast.Forecast;
import com.example.orders.process.DeliveryForecast.Past;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeliveryForecastTest {

  private static final Instant SINCE = Instant.parse("2026-12-10T12:00:00Z");

  /** Ten orders that were at the step for 1 to 10 minutes and were delivered a minute later, and two that were cancelled after 10. */
  private static List<Past> past() {
    List<Past> past = new ArrayList<>();
    for (int minutes = 1; minutes <= 10; minutes++) {
      past.add(new Past(minutes * 60_000L, (minutes + 1) * 60_000L));
    }
    past.add(new Past(600_000, null));
    past.add(new Past(600_000, null));
    return past;
  }

  private static Forecast after(int seconds) {
    return DeliveryForecast.forecast("Wait", "Wait for it", SINCE, SINCE.plusSeconds(seconds), past(), false);
  }

  @Test
  void whatBecameOfTheOrdersBeforeIt() {
    Forecast f = after(0);
    assertThat(f.available()).isTrue();
    assertThat(f.basedOn()).isEqualTo(12);
    assertThat(f.delivered()).isEqualTo(10);
    assertThat(f.likelyAt()).isEqualTo(SINCE.plusSeconds(6 * 60));
    assertThat(f.lateAt()).isEqualTo(SINCE.plusSeconds(10 * 60));
  }

  @Test
  void theForecastMovesOnWhileItWaits() {
    Forecast f = after(5 * 60);
    assertThat(f.basedOn()).as("those that were there 5 minutes or longer").isEqualTo(8);
    assertThat(f.likelyAt()).isAfter(after(0).likelyAt()).isAfter(SINCE.plusSeconds(5 * 60));
  }

  @Test
  void withoutEnoughOrdersItSaysWhy() {
    assertThat(after(3600)).extracting(Forecast::available, Forecast::likelyAt).containsExactly(false, null);
    assertThat(after(3600).message()).contains("longer than nearly all of the 12");
    assertThat(DeliveryForecast.forecast("Wait", "Wait", SINCE, SINCE, past().subList(0, 3), false).message()).startsWith("Too few");
  }

  @Test
  void aStepThatLeadsNowhereHasNoDate() {
    Forecast f = DeliveryForecast.forecast("Reject", "Reject", SINCE, SINCE, java.util.Collections.nCopies(9, new Past(10, null)), false);
    assertThat(f.available()).isTrue();
    assertThat(f.delivered()).isZero();
    assertThat(f.likelyAt()).isNull();
  }
}
