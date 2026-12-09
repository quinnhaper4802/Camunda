package com.example.orders.workers;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.config.AppProperties;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** How many approval rounds register-order hands to "Approve order". */
class RegistrationWorkerTest {

  private final RegistrationWorker worker = new RegistrationWorker(null, new AppProperties(null, null, null,
      null, null, null, null,
      new AppProperties.Approval(Duration.ofMinutes(2), Duration.ofMinutes(5), new BigDecimal("10000")), null));

  @Test
  void fourEyesFromTheConfiguredAmount() {
    assertThat(worker.approvalRounds(9999.99)).containsExactly(1);
    assertThat(worker.approvalRounds(10000.0)).containsExactly(1, 2);
    assertThat(worker.approvalRounds(25000.0)).containsExactly(1, 2);
    assertThat(worker.approvalRounds(null)).containsExactly(1);
  }
}
