package com.example.orders.waitlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.inventory.ProductEntity;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.inventory.ProductRepository;
import com.example.orders.waitlist.Waitlist.Entry;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(Waitlist.class)
class WaitlistTest {

  @Autowired private Waitlist waitlist;
  @Autowired private ProductRepository products;
  @Autowired private TestEntityManager db;

  @BeforeEach
  void products() {
    products.save(new ProductEntity("OUT", "Lamp", 0, 1, 5));
    products.save(new ProductEntity("IN", "Chair", 3, 1, 5));
    products.save(new ProductEntity("GONE", "Old desk", 0, 0, 0));
  }

  private Entry joinStarted(String sku, String email) {
    Entry e = waitlist.join(sku, email, 30);
    waitlist.started(e.waitlistId(), 1L);
    return e;
  }

  private void stock(String sku, int stock) {
    db.flush();
    db.getEntityManager().createNativeQuery("update products set stock = ?1 where sku = ?2").setParameter(1, stock).setParameter(2, sku).executeUpdate();
    db.clear();
  }

  @Test
  void onlyForAProductThatIsOutOfStockAndWillComeBack() {
    Entry e = waitlist.join("OUT", " anna@example.com ", 10);
    assertThat(e.status()).isEqualTo("WAITING");
    assertThat(e.customerEmail()).isEqualTo("anna@example.com");
    assertThat(e.productName()).isEqualTo("Lamp");
    assertThat(Duration.between(Instant.now(), e.waitUntil()).toDays()).isEqualTo(9); // 10 days minus a moment
    assertThatThrownBy(() -> waitlist.join("OUT", "ANNA@example.com", 10)).hasMessageContaining("409").hasMessageContaining("already");
    assertThatThrownBy(() -> waitlist.join("IN", "anna@example.com", 10)).hasMessageContaining("409").hasMessageContaining("ordered now");
    assertThatThrownBy(() -> waitlist.join("GONE", "anna@example.com", 10)).hasMessageContaining("discontinued");
    assertThatThrownBy(() -> waitlist.join("NOPE", "anna@example.com", 10)).isInstanceOf(ProductNotFoundException.class);
    assertThatThrownBy(() -> waitlist.join("OUT", "anna", 10)).hasMessageContaining("400");
  }

  @Test
  void whenTheProductIsBackEveryWaitingCustomerIsToldOnceOldestFirst() {
    Entry first = joinStarted("OUT", "a@example.com");
    Entry second = joinStarted("OUT", "b@example.com");
    Entry notStarted = waitlist.join("OUT", "c@example.com", 30); // no process instance yet
    assertThat(waitlist.backInStock()).isEmpty();

    stock("OUT", 2);
    var back = waitlist.backInStock();
    assertThat(back).extracting(b -> b.getKey().getWaitlistId()).containsExactly(first.waitlistId(), second.waitlistId());
    assertThat(back).extracting(java.util.Map.Entry::getValue).containsOnly(2);
    assertThat(notStarted.waitlistId()).isNotIn(back.stream().map(b -> b.getKey().getWaitlistId()).toList());

    waitlist.toldCamunda(first.waitlistId(), 2);
    assertThat(waitlist.backInStock()).extracting(b -> b.getKey().getWaitlistId()).containsExactly(second.waitlistId());
    assertThat(waitlist.get(first.waitlistId()).stockWhenBack()).isEqualTo(2);
    assertThat(waitlist.get(first.waitlistId()).status()).as("waiting until the process tells the customer").isEqualTo("WAITING");
  }

  @Test
  void theNotificationsEndTheWaitOnce() {
    Entry told = joinStarted("OUT", "a@example.com");
    Entry left = joinStarted("OUT", "b@example.com");
    Entry expired = joinStarted("OUT", "c@example.com");
    assertThat(waitlist.notified(told.waitlistId(), "WAITLIST_JOINED").status()).isEqualTo("WAITING");
    assertThat(waitlist.notified(told.waitlistId(), "BACK_IN_STOCK").status()).isEqualTo("NOTIFIED");
    assertThat(waitlist.notified(told.waitlistId(), "WAITLIST_EXPIRED").status()).as("ended already").isEqualTo("NOTIFIED");
    assertThat(waitlist.notified(left.waitlistId(), "WAITLIST_LEFT").status()).isEqualTo("LEFT");
    assertThat(waitlist.notified(expired.waitlistId(), "WAITLIST_EXPIRED").endedAt()).isNotNull();

    assertThatThrownBy(() -> waitlist.checkLeaving(told.waitlistId())).hasMessageContaining("notified, not waiting");
    assertThatThrownBy(() -> waitlist.checkLeaving("WL-NONE")).hasMessageContaining("404");
    assertThat(waitlist.join("OUT", "a@example.com", 30).status()).as("can join again").isEqualTo("WAITING");
  }

  @Test
  void overviewCountsTheWaitingPerProduct() {
    products.save(new ProductEntity("OUT2", "Rug", 0, 1, 5));
    joinStarted("OUT", "a@example.com");
    joinStarted("OUT", "b@example.com");
    Entry rug = joinStarted("OUT2", "a@example.com");
    waitlist.notified(rug.waitlistId(), "WAITLIST_LEFT");
    joinStarted("OUT2", "c@example.com");

    var all = waitlist.overview(null, null, 10);
    assertThat(all.waiting()).isEqualTo(3);
    assertThat(all.products()).extracting(Waitlist.Waiting::sku, Waitlist.Waiting::waiting)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("OUT", 2L), org.assertj.core.groups.Tuple.tuple("OUT2", 1L));
    assertThat(all.entries()).hasSize(4);
    assertThat(waitlist.overview("OUT2", "LEFT", 10).entries()).extracting(Entry::waitlistId).containsExactly(rug.waitlistId());
    assertThat(waitlist.overview(null, "WAITING", 2).entries()).hasSize(2);
  }
}
