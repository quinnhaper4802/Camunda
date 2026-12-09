package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

class JobMonitorTest {

  @Test
  void jobTypesComeFromTheAppsBpmnWithTheProcessesThatUseThem() throws Exception {
    var types = JobMonitor.declaredTypes(new PathMatchingResourcePatternResolver().getResources("classpath*:camunda/*.bpmn"));
    assertThat(types.get("ship-order").processes()).containsExactly("shipping-process");
    assertThat(types.get("ship-order").kind()).isEqualTo("TASK");
    // The four-eyes rule is a task listener on "Approve order"
    assertThat(types.get("approval-four-eyes").kind()).isEqualTo("TASK_LISTENER");
    // ... and an execution listener starts when the task opens
    assertThat(types.get("approval-opened").kind()).isEqualTo("EXECUTION_LISTENER");
    assertThat(types.get("notify-customer").processes()).containsExactly("order-process");
    assertThat(types).containsKey("io.camunda:http-json:1");
    // FEEL expressions as types are left out: they are only known when the process runs
    assertThat(types.keySet()).noneMatch(t -> t.startsWith("="));
  }

  @Test
  void healthOfAJobType() {
    assertThat(JobMonitor.health(1, 3, 0, 10)).isEqualTo("INCIDENTS");
    assertThat(JobMonitor.health(0, 2, 0, 10)).isEqualTo("RETRYING");
    assertThat(JobMonitor.health(0, 0, 0, 0)).isEqualTo("IDLE");
    assertThat(JobMonitor.health(0, 0, 4, 4)).isEqualTo("WAITING");
    assertThat(JobMonitor.health(0, 0, 4, 40)).isEqualTo("OK");
  }
}
