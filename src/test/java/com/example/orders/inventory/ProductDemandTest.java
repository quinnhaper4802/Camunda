package com.example.orders.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.inventory.ProductDemand.Product;
import com.example.orders.inventory.ProductDemand.Report;
import com.example.orders.inventory.StockReservationEntity.Status;
import com.example.orders.order.OrderService;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, ProductDemand.class})
class ProductDemandTest {

  @Autowired private OrderService orders;
  @Autowired private ProductDemand demand;
  @Autowired private TestEntityManager db;

  private void order(String id, String sku, int quantity, Status status) {
    orders.register(id, null, "api", "ana@example.com", "VIP", 10.0);
    db.persist(new StockReservationEntity(id, 1, sku, quantity, status, null));
  }

  @BeforeEach
  void orders() {
    order("ORD-1", "A", 4, Status.COMMITTED);
    order("ORD-2", "A", 2, Status.RESERVED);
    order("ORD-3", "A", 1, Status.RELEASED);
    order("ORD-4", "B", 9, Status.UNAVAILABLE);
    order("ORD-5", "C", 1, Status.COMMITTED);
    db.getEntityManager().createNativeQuery("insert into returns (return_id, order_id, reason, status, restocked, created_at, updated_at, version) "
        + "values ('RET-1', 'ORD-1', 'OTHER', 'REFUNDED', false, now(), now(), 0), ('RET-2', 'ORD-5', 'OTHER', 'REQUESTED', false, now(), now(), 0)").executeUpdate();
    db.flush();
    db.clear();
  }

  @Test
  void unitsAreCountedByWhatBecameOfThem() {
    Report r = demand.report(30, 10);
    assertThat(r.products()).extracting(Product::sku).containsExactly("B", "A", "C"); // most asked for first
    Product a = r.products().get(1);
    assertThat(new long[] {a.orders(), a.sold(), a.open(), a.givenUp(), a.missed(), a.returned()})
        .containsExactly(3, 4, 2, 1, 0, 4);
    assertThat(r.sold()).isEqualTo(5);
    assertThat(r.missed()).isEqualTo(9);
    assertThat(r.returned()).isEqualTo(4);
    assertThat(r.products().get(0).daysLeft()).as("nothing was taken").isNull();
  }

  @Test
  void theRateCountsWhatWasTakenOverAtLeastOneDay() {
    Report r = demand.report(30, 10);
    assertThat(r.days()).isEqualTo(1);
    assertThat(r.products().get(1).perDay()).isEqualTo(6);
    assertThat(r.products().get(1).daysLeft()).isZero(); // not in the catalogue: no stock
    Instant now = Instant.parse("2026-12-10T12:00:00Z");
    assertThat(ProductDemand.days(Instant.parse("2026-12-08T00:00:00Z"), now, 30)).isEqualTo(2.5);
    assertThat(ProductDemand.days(Instant.parse("2026-11-01T00:00:00Z"), now, 7)).isEqualTo(7);
  }

  @Test
  void theRestIsCounted() {
    Report r = demand.report(30, 1);
    assertThat(r.products()).hasSize(1);
    assertThat(r.more()).isEqualTo(2);
    assertThat(r.sold()).isEqualTo(5);
  }
}
