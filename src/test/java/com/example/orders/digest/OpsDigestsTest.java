package com.example.orders.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orders.digest.DigestSource.Figures;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

@DataJpaTest
class OpsDigestsTest {

  private static final Figures QUIET = new Figures(3, 2, new BigDecimal("1234.5"), 0, 1, 0, 4, 0, 0, 0, 0);
  private static final Figures BUSY = new Figures(5, 1, BigDecimal.TEN, 2, 3, 1, 6, 1, 0, 0, 1);

  @Autowired private OpsDigestRepository repository;

  @Test
  void firstCoversADayThenSinceTheLastOneAndAJobThatComesAgainGetsTheSameDigest() {
    Instant now = Instant.parse("2026-12-13T07:00:00Z");
    DigestSource source = mock(DigestSource.class);
    when(source.read(any(), any())).thenReturn(QUIET, BUSY);
    var first = new OpsDigests(repository, source, new ObjectMapper(), Clock.fixed(now, ZoneOffset.UTC)).collect(11L, null, null);
    assertThat(first.trigger()).isEqualTo(OpsDigests.SCHEDULED);
    assertThat(first.periodFrom()).isEqualTo(now.minus(Duration.ofDays(1)));
    assertThat(first.attention()).isEmpty();
    assertThat(first.text()).isEqualTo("Ops digest since 12 Dec 07:00 UTC: 3 orders placed, 2 completed (1,234.50), 0 failed; "
        + "1 running, 4 open user tasks. All quiet.");

    var later = new OpsDigests(repository, source, new ObjectMapper(), Clock.fixed(now.plus(Duration.ofHours(5)), ZoneOffset.UTC));
    var second = later.collect(12L, OpsDigests.REQUESTED, "api");
    assertThat(second.periodFrom()).isEqualTo(now);
    assertThat(second.requestedBy()).isEqualTo("api");
    assertThat(second.attention()).containsExactly(
        "1 open incident (look at them in the Incidents tab)", "1 user task is overdue (see the Tasks tab)",
        "2 orders failed (since the last digest)", "1 stock count waits for a manager (in the Inventory tab)");
    assertThat(second.text()).contains("Needs attention: 1 open incident").endsWith("Inventory tab).");

    assertThat(later.collect(12L, OpsDigests.REQUESTED, "api").digestId()).isEqualTo(second.digestId());
    verify(source, times(2)).read(any(), any());
    later.sent(second.digestId(), "ops@example.com");
    assertThat(later.latest(5)).extracting(OpsDigests.Digest::digestId).containsExactly(second.digestId(), first.digestId());
    assertThat(later.get(second.digestId()).sentTo()).isEqualTo("ops@example.com");
    assertThat(later.get(second.digestId()).figures()).isEqualTo(BUSY);
  }
}
