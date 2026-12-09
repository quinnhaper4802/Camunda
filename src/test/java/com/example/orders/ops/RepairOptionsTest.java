package com.example.orders.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.OpsProcessService.Situation;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which repairs an order offers, depending on where its process instance is. */
class RepairOptionsTest {

  private static Situation at(int version, Long shipTask, Long incident, Long approval) {
    return new Situation(1L, version, 20, "ACTIVE", shipTask == null ? null : 2L, shipTask, incident,
        incident == null ? null : 9L, incident == null ? null : "Shipping provider unavailable", approval);
  }

  private static List<String> actions(Situation s, boolean ended, boolean decided) {
    return RepairService.options(s, ended, decided).stream().map(RepairService.Option::action).toList();
  }

  @Test
  void aFailedShipmentCanBeRetriedOrShippedByHand() {
    assertThat(actions(at(20, 5L, 7L, null), false, false))
        .containsExactly(RepairService.RETRY_SHIPPING, RepairService.SHIP_MANUALLY);
    // Still retrying, no incident yet: only skipping makes sense
    assertThat(actions(at(20, 5L, null, null), false, false)).containsExactly(RepairService.SHIP_MANUALLY);
  }

  @Test
  void theAiReviewIsReRunOnlyBeforeAnyoneDecided() {
    assertThat(actions(at(20, null, null, 3L), false, false)).containsExactly(RepairService.RERUN_AI_REVIEW);
    assertThat(actions(at(20, null, null, 3L), false, true)).isEmpty();
  }

  @Test
  void anOrderOnAnOlderVersionCanMove() {
    assertThat(actions(at(6, null, null, null), false, false)).containsExactly(RepairService.MOVE_TO_LATEST);
    assertThat(RepairService.options(at(6, null, null, null), false, false).get(0).label())
        .isEqualTo("Move to version 20");
    assertThat(actions(at(20, null, null, null), false, false)).isEmpty();
  }

  @Test
  void nothingToRepairOnceTheOrderOrItsInstanceEnded() {
    assertThat(actions(at(6, 5L, 7L, 3L), true, false)).isEmpty();
    Situation completed = new Situation(1L, 6, 20, "COMPLETED", null, null, null, null, null, null);
    assertThat(actions(completed, false, false)).isEmpty();
  }

  @Test
  void saysWhyARepairIsNotOffered() {
    assertThat(RepairService.whyNot(RepairService.RETRY_SHIPPING, at(20, null, null, null))).contains("no incident");
    assertThat(RepairService.whyNot(RepairService.RERUN_AI_REVIEW, at(20, null, null, 3L))).contains("already decided");
    assertThat(RepairService.whyNot(RepairService.RERUN_AI_REVIEW, at(20, null, null, null))).contains("not waiting");
    assertThat(RepairService.whyNot(RepairService.MOVE_TO_LATEST, at(20, null, null, null))).contains("newest version (20)");
  }
}
