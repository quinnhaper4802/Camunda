package com.example.orders.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.inventory.InventoryService.ReservationResult;
import com.example.orders.inventory.StockReservationEntity.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

/** Stock logic against an in-memory H2 database. */
@DataJpaTest
@Import(InventoryService.class)
class InventoryServiceTest {

  @Autowired private InventoryService inventory;

  @BeforeEach
  void products() {
    inventory.save("MOUSE", "Mouse", 10, 3, 20);
    inventory.save("RETRO", "Discontinued thing", 1, 0, 0);
  }

  @Test
  void reservingTakesStockAndARetryDoesNotTakeItTwice() {
    ReservationResult first = inventory.reserve("ORD-1", 1, "MOUSE", 4);
    ReservationResult retry = inventory.reserve("ORD-1", 1, "MOUSE", 4);

    assertThat(first.reserved()).isTrue();
    assertThat(retry.reserved()).isTrue();
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(6);
    assertThat(inventory.product("MOUSE").reserved()).isEqualTo(4);
  }

  @Test
  void notEnoughOrUnknownStockIsUnavailableAndTakesNothing() {
    ReservationResult tooMany = inventory.reserve("ORD-2", 1, "MOUSE", 11);
    ReservationResult unknown = inventory.reserve("ORD-2", 2, "NOPE", 1);

    assertThat(tooMany.reserved()).isFalse();
    assertThat(tooMany.reason()).isEqualTo("Only 10 in stock");
    assertThat(unknown.reserved()).isFalse();
    assertThat(unknown.reason()).isEqualTo("Unknown product");
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(10);
    assertThat(inventory.reservations("ORD-2")).extracting(InventoryService.ReservationView::status)
        .containsExactly(Status.UNAVAILABLE, Status.UNAVAILABLE);
  }

  @Test
  void releasePutsStockBackOnceAndOnlyForReservedLines() {
    inventory.reserve("ORD-3", 1, "MOUSE", 2);
    inventory.reserve("ORD-3", 2, "MOUSE", 3);
    inventory.reserve("ORD-3", 3, "MOUSE", 50); // unavailable

    assertThat(inventory.release("ORD-3")).isEqualTo(2);
    assertThat(inventory.release("ORD-3")).isZero(); // compensation may run again
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(10);
    assertThat(inventory.reservations("ORD-3")).extracting(InventoryService.ReservationView::status)
        .containsExactly(Status.RELEASED, Status.RELEASED, Status.UNAVAILABLE);
  }

  @Test
  void shippedStockCanNoLongerBeReleased() {
    inventory.reserve("ORD-4", 1, "MOUSE", 2);
    assertThat(inventory.commit("ORD-4")).isEqualTo(1);

    assertThat(inventory.release("ORD-4")).isZero();
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(8);
    assertThat(inventory.product("MOUSE").reserved()).isZero();
  }

  @Test
  void reachingTheReorderLevelAsksForARestockOnlyOnce() {
    assertThat(inventory.reserve("ORD-5", 1, "MOUSE", 6).restockNeeded()).isFalse(); // 4 left
    assertThat(inventory.reserve("ORD-6", 1, "MOUSE", 1).restockNeeded()).isTrue();  // 3 left = level
    assertThat(inventory.reserve("ORD-7", 1, "MOUSE", 1).restockNeeded()).isFalse(); // already requested
    assertThat(inventory.product("MOUSE").status()).isEqualTo("RESTOCKING");
  }

  @Test
  void discontinuedProductsAreNeverRestocked() {
    assertThat(inventory.reserve("ORD-8", 1, "RETRO", 1).restockNeeded()).isFalse();
    assertThatThrownBy(() -> inventory.purchaseOrderFor("RETRO")).isInstanceOf(NotReorderableException.class);
    assertThatThrownBy(() -> inventory.requestRestock("RETRO")).isInstanceOf(NotReorderableException.class);
    assertThat(inventory.product("RETRO").status()).isEqualTo("DISCONTINUED");
  }

  @Test
  void deliveryAddsStockOncePerPurchaseOrder() {
    inventory.requestRestock("MOUSE");
    assertThat(inventory.purchaseOrderFor("MOUSE").quantity()).isEqualTo(20);

    inventory.addStock("MOUSE", 20, "PO-1");
    inventory.addStock("MOUSE", 20, "PO-1"); // retried job

    assertThat(inventory.product("MOUSE").stock()).isEqualTo(30);
    assertThat(inventory.product("MOUSE").restockRequested()).isFalse();
    assertThat(inventory.product("MOUSE").status()).isEqualTo("OK");
  }

  @Test
  void unknownProductThrowsNotFound() {
    assertThatThrownBy(() -> inventory.product("NOPE")).isInstanceOf(ProductNotFoundException.class);
    assertThatThrownBy(() -> inventory.requestRestock("NOPE")).isInstanceOf(ProductNotFoundException.class);
  }

  @Test
  void recalledProductCantBeReservedOrRestocked() {
    inventory.reserve("ORD-9", 1, "MOUSE", 2);
    inventory.commit("ORD-9"); // delivered before the recall
    assertThat(inventory.markRecalled("MOUSE")).isTrue();
    assertThat(inventory.markRecalled("MOUSE")).isFalse();

    ReservationResult after = inventory.reserve("ORD-10", 1, "MOUSE", 1);
    assertThat(after.reserved()).isFalse();
    assertThat(after.reason()).isEqualTo("Recalled");
    assertThat(inventory.recalledAmong(java.util.List.of("MOUSE", "RETRO", "NOPE"))).containsExactly("MOUSE");
    assertThatThrownBy(() -> inventory.requestRestock("MOUSE")).isInstanceOf(NotReorderableException.class);
    assertThatThrownBy(() -> inventory.purchaseOrderFor("MOUSE")).isInstanceOf(NotReorderableException.class);

    // A returned unit and a late supplier delivery go to quarantine, not on the shelf
    assertThat(inventory.returnToStock("ORD-9")).isEmpty();
    inventory.addStock("MOUSE", 20, "PO-LATE");
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(8);
    assertThat(inventory.product("MOUSE").quarantined()).isEqualTo(22);
    assertThat(inventory.product("MOUSE").status()).isEqualTo("RECALLED");
  }

  @Test
  void recalledProductKeepsItsStockFrozen() {
    inventory.markRecalled("MOUSE");
    inventory.quarantineShelfStock("MOUSE");

    assertThatThrownBy(() -> inventory.save("MOUSE", "Mouse", 5, 3, 20))
        .isInstanceOf(ProductRecalledException.class);
    assertThatThrownBy(() -> inventory.save("MOUSE", "Mouse", 0, 3, 99))
        .isInstanceOf(ProductRecalledException.class);
    assertThat(inventory.save("MOUSE", "Mouse (recalled)", 0, 3, 20).name()).isEqualTo("Mouse (recalled)");
    assertThat(inventory.product("MOUSE").stock()).isZero();
    assertThat(inventory.product("MOUSE").quarantined()).isEqualTo(10);
  }

  // ---------- Back-orders ----------

  @Test
  void anOrderCanWaitForAProductThatIsReorderedButNotForOthers() {
    inventory.save("EMPTY", "Out of stock, reordered", 0, 0, 5);

    assertThat(inventory.reserve("ORD-B1", 1, "EMPTY", 1).backorderable()).isTrue();
    assertThat(inventory.reserve("ORD-B1", 2, "MOUSE", 50).backorderable()).isTrue(); // only 10
    assertThat(inventory.reserve("ORD-B1", 3, "RETRO", 5).backorderable()).isFalse(); // discontinued
    assertThat(inventory.reserve("ORD-B1", 4, "NOPE", 1).backorderable()).isFalse();  // unknown
    assertThat(inventory.reserve("ORD-B1", 1, "EMPTY", 1).backorderable()).isTrue();  // retried job: same answer
    assertThat(inventory.reserve("ORD-B2", 1, "MOUSE", 1).backorderable()).isFalse(); // reserved: nothing to wait for

    inventory.markRecalled("EMPTY");
    assertThat(inventory.reserve("ORD-B3", 1, "EMPTY", 1).backorderable()).isFalse();
  }

  @Test
  void aResumedBackorderAsksAgainOnlyForTheMissingLines() {
    inventory.save("EMPTY", "Out of stock, reordered", 0, 0, 5);
    inventory.reserve("ORD-B4", 1, "MOUSE", 2);
    inventory.reserve("ORD-B4", 2, "EMPTY", 3);

    assertThat(inventory.forgetUnavailable("ORD-B4")).isEqualTo(1);
    inventory.addStock("EMPTY", 5, "PO-1");
    ReservationResult again = inventory.reserve("ORD-B4", 2, "EMPTY", 3);

    assertThat(again.reserved()).isTrue();
    assertThat(inventory.product("EMPTY").stock()).isEqualTo(2);
    assertThat(inventory.product("MOUSE").stock()).isEqualTo(8); // line 1 held all along, not taken twice
    assertThat(inventory.reservations("ORD-B4")).extracting(InventoryService.ReservationView::status)
        .containsExactly(Status.RESERVED, Status.RESERVED);
  }

  // ---------- Stock history ----------

  @Test
  void everyChangeOfTheStockIsWrittenDownWithItsReason() {
    inventory.save("LEDGER", "Ledger", 20, 0, 10, "anna");
    inventory.reserve("ORD-L1", 1, "LEDGER", 5);
    inventory.reserve("ORD-L1", 1, "LEDGER", 5); // retried job: no second movement
    inventory.reserve("ORD-L2", 1, "LEDGER", 99); // not enough: nothing moved
    inventory.release("ORD-L1");
    inventory.reserve("ORD-L3", 1, "LEDGER", 2);
    inventory.commit("ORD-L3");
    inventory.returnToStock("ORD-L3");
    inventory.addStock("LEDGER", 10, "PO-9");
    inventory.addStock("LEDGER", 10, "PO-9"); // booked already
    inventory.save("LEDGER", "Renamed", 30, 1, 10, "anna"); // same stock
    inventory.save("LEDGER", "Renamed", 25, 1, 10, "anna");
    inventory.markRecalled("LEDGER");
    inventory.reserve("ORD-L4", 1, "LEDGER", 1);
    inventory.quarantineShelfStock("LEDGER");
    inventory.addStock("LEDGER", 10, "PO-10"); // straight to quarantine

    var history = inventory.movements("LEDGER", 50);
    assertThat(history.movements()).extracting(InventoryService.Movement::kind, InventoryService.Movement::change,
        InventoryService.Movement::stockAfter, InventoryService.Movement::quarantined, InventoryService.Movement::reference).containsExactly(
        org.assertj.core.groups.Tuple.tuple("DELIVERED", 0, 0, 10, "PO-10"),
        org.assertj.core.groups.Tuple.tuple("QUARANTINED", -25, 0, 25, null),
        org.assertj.core.groups.Tuple.tuple("CORRECTED", -5, 25, 0, "anna"),
        org.assertj.core.groups.Tuple.tuple("DELIVERED", 10, 30, 0, "PO-9"),
        org.assertj.core.groups.Tuple.tuple("RETURNED", 2, 20, 0, "ORD-L3"),
        org.assertj.core.groups.Tuple.tuple("RESERVED", -2, 18, 0, "ORD-L3"),
        org.assertj.core.groups.Tuple.tuple("RELEASED", 5, 20, 0, "ORD-L1"),
        org.assertj.core.groups.Tuple.tuple("RESERVED", -5, 15, 0, "ORD-L1"),
        org.assertj.core.groups.Tuple.tuple("CREATED", 20, 20, 0, "anna"));
    assertThat(history.stock()).isEqualTo(history.movements().get(0).stockAfter());
    assertThat(inventory.movements("LEDGER", 2).movements()).hasSize(2);
    assertThat(inventory.movements("LEDGER", 2).total()).isEqualTo(9);
    assertThatThrownBy(() -> inventory.movements("NOPE", 2)).isInstanceOf(ProductNotFoundException.class);
  }
}
