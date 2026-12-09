package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Turning Camunda's "completion denied by a task listener" error into the listener's reason. */
class ApprovalDenialTest {

  @Test
  void reasonIsTakenFromTheDenial() {
    String message = "Failed with code 409: 'Conflict'. Details: * title: INVALID_STATE * detail: Command 'COMPLETE' "
        + "rejected with code 'INVALID_STATE': Completion of the User Task with key '42' was denied by Task Listener. "
        + "Reason to deny: 'anna already decided round 1 of this order'";
    assertThat(OrderProcessService.deniedReason(message)).isEqualTo("anna already decided round 1 of this order");
    assertThat(OrderProcessService.deniedReason("Completion was denied")).isEqualTo("The approval was denied by a task listener.");
    assertThat(OrderProcessService.deniedReason("Connection refused")).isNull();
    assertThat(OrderProcessService.deniedReason(null)).isNull();
  }
}
