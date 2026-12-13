package com.example.orders.workers;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebhookWorkerTest {

  @Test
  void waitsTwiceAsLongEachTimeUpToAMinute() {
    assertThat(WebhookWorker.waitSeconds(1)).isEqualTo(2);
    assertThat(WebhookWorker.waitSeconds(2)).isEqualTo(4);
    assertThat(WebhookWorker.waitSeconds(5)).isEqualTo(32);
    assertThat(WebhookWorker.waitSeconds(6)).isEqualTo(60);
    assertThat(WebhookWorker.waitSeconds(99)).isEqualTo(60);
  }
}
