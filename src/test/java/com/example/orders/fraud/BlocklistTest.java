package com.example.orders.fraud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.config.AppProperties;
import com.example.orders.fraud.Blocklist.Entry;
import com.example.orders.order.FraudCheck;
import com.example.orders.order.OrderService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;

@DataJpaTest
@Import({OrderService.class, FraudService.class, Blocklist.class, BlocklistTest.Config.class})
class BlocklistTest {

  @TestConfiguration
  static class Config {
    @Bean
    AppProperties appProperties() {
      return new AppProperties(null, null, null, null, null, null, null, null,
          new AppProperties.Fraud(List.of("blocked.test"), 2, Duration.ofMinutes(10)));
    }
  }

  @Autowired private Blocklist blocklist;
  @Autowired private FraudService fraud;
  @Autowired private OrderService orders;
  @Autowired private TestEntityManager db;

  private FraudCheck check(String orderId, String email) {
    orders.register(orderId, null, "api", email, "STANDARD", 100.0);
    return fraud.checkEmail(orderId, email);
  }

  @Test
  void anAddressOrADomainBlocksOrFlagsAsItsEntrySays() {
    blocklist.add("@Shady.Example", "BLOCK", "chargebacks", null, "anna");
    blocklist.add(" Sam@Fine.Example ", "FLAG", "asked for a refund twice", null, "anna");
    FraudCheck blocked = check("ORD-1", "x@SHADY.example");
    assertThat(blocked.blocked()).isTrue();
    assertThat(blocked.reason()).contains("shady.example", "chargebacks");
    FraudCheck flagged = check("ORD-2", "sam@fine.example");
    assertThat(flagged.flagged()).isTrue();
    assertThat(flagged.blocked()).isFalse();
    assertThat(check("ORD-3", "other@fine.example").flagged()).isFalse();
    assertThat(check("ORD-4", "sam@blocked.test").blocked()).as("the configured domains still block").isTrue();
  }

  @Test
  void theAddressWinsOverItsDomain() {
    blocklist.add("big.example", "BLOCK", "fraud wave", null, "anna");
    blocklist.add("ceo@big.example", "FLAG", "real customer, check by hand", null, "anna");
    assertThat(check("ORD-1", "ceo@big.example").blocked()).isFalse();
    assertThat(check("ORD-2", "intern@big.example").blocked()).isTrue();
  }

  @Test
  void hitsAreCountedOncePerOrder() {
    Entry e = blocklist.add("shady.example", "BLOCK", "x", null, "anna");
    check("ORD-1", "a@shady.example");
    fraud.checkEmail("ORD-1", "a@shady.example"); // a retried job
    check("ORD-2", "b@shady.example");
    Entry after = blocklist.list().stream().filter(x -> e.entryId().equals(x.entryId())).findFirst().orElseThrow();
    assertThat(after.hits()).isEqualTo(2);
    assertThat(after.lastOrderId()).isEqualTo("ORD-2");
  }

  @Test
  void anExpiredEntryIsGoneAndCanBeAddedAgain() {
    Entry e = blocklist.add("shady.example", "BLOCK", "for a week", 7, "anna");
    assertThatThrownBy(() -> blocklist.add("SHADY.example", "FLAG", "again", null, "anna")).hasMessageContaining("409");
    var entity = db.find(BlocklistEntryEntity.class, e.entryId());
    ReflectionTestUtils.setField(entity, "expiresAt", Instant.now().minusSeconds(1));
    db.flush();
    assertThat(blocklist.list()).extracting(Entry::value).containsExactly("blocked.test");
    assertThat(check("ORD-1", "a@shady.example").flagged()).isFalse();
    assertThat(blocklist.add("shady.example", "FLAG", "again", null, "anna").action()).isEqualTo("FLAG");
  }

  @Test
  void listedWithTheConfiguredDomainsFirst() {
    blocklist.add("one.example", "BLOCK", "x", null, "anna");
    assertThat(blocklist.list()).extracting(Entry::value, Entry::builtIn)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("blocked.test", true), org.assertj.core.groups.Tuple.tuple("one.example", false));
    assertThatThrownBy(() -> blocklist.add("blocked.test", "BLOCK", "x", null, "anna")).hasMessageContaining("configuration");
  }

  @Test
  void removedOnce() {
    Entry e = blocklist.add("one.example", "BLOCK", "x", null, "anna");
    blocklist.remove(e.entryId(), "anna");
    assertThatThrownBy(() -> blocklist.remove(e.entryId(), "anna")).hasMessageContaining("404");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "nope", "a@b", "@", "x@@y.com", "has space.com", "-bad.com", "a@-bad.com"})
  void whatIsNeitherAnAddressNorADomain(String value) {
    assertThatThrownBy(() -> Blocklist.normalize(value)).hasMessageContaining("400");
  }
}
