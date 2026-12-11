package com.example.orders.tags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.tags.OrderTags.TagCount;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import({OrderService.class, OrderTags.class})
class OrderTagsTest {

  @Autowired private OrderService orders;
  @Autowired private OrderTags tags;

  @BeforeEach
  void orders() throws Exception {
    orders.register("ORD-1", 1L, "api", "ana@example.com", "VIP", 10.0);
    Thread.sleep(5);
    orders.register("ORD-2", 2L, "api", "ben@example.com", "VIP", 10.0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"Call back", "#call-back", "  CALL_BACK ", "call -- back-"})
  void waysToWriteTheSameTag(String text) {
    assertThat(OrderTags.normalize(text)).isEqualTo("call-back");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "#", "-", "a/b", "<b>", "x#y", "1234567890123456789012345678901"})
  void whatIsNotATag(String text) {
    assertThatThrownBy(() -> OrderTags.normalize(text)).hasMessageContaining("400");
  }

  @Test
  void aTagIsThereOnceAndFindsItsOrders() {
    tags.add("ORD-1", "Müller", "api");
    assertThat(tags.add("ORD-1", "Call back", "api")).containsExactly("call-back", "müller");
    assertThat(tags.add("ORD-1", "#CALL back", "api")).hasSize(2);
    tags.add("ORD-2", "call-back", "api");
    assertThat(tags.all()).containsExactly(new TagCount("call-back", 2), new TagCount("müller", 1));
    assertThat(tags.ordersWith("Call Back", 10)).extracting(OrderEntity::getOrderId).containsExactly("ORD-2", "ORD-1");
    assertThat(tags.ordersWith("call-back", 1)).hasSize(1);
    assertThat(tags.ordersWith("nobody", 10)).isEmpty();
    assertThat(tags.ofAll(List.of("ORD-1", "ORD-9"))).isEqualTo(Map.of("ORD-1", List.of("call-back", "müller")));
    assertThat(tags.ofAll(List.of())).isEmpty();
  }

  @Test
  void removedOnce() {
    tags.add("ORD-1", "call-back", "api");
    tags.remove("ORD-1", "call back");
    assertThat(tags.of("ORD-1")).isEmpty();
    assertThatThrownBy(() -> tags.remove("ORD-1", "call-back")).hasMessageContaining("404");
  }

  @Test
  void anUnknownOrderAndTooManyTagsAreRefused() {
    assertThatThrownBy(() -> tags.add("ORD-9", "x", "api")).isInstanceOf(OrderNotFoundException.class);
    for (int i = 0; i < OrderTags.MAX_PER_ORDER; i++) {
      tags.add("ORD-2", "tag-" + i, "api");
    }
    assertThat(tags.add("ORD-2", "tag-3", "api")).hasSize(OrderTags.MAX_PER_ORDER);
    assertThatThrownBy(() -> tags.add("ORD-2", "one-more", "api")).hasMessageContaining("409");
  }
}
