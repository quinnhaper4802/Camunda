package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.process.InstanceFinder.Match;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** How a typed value becomes the JSON the variable search compares, and what an instance is about. */
class InstanceFinderTest {

  private final InstanceFinder finder = new InstanceFinder(null);

  @Test
  void typedValuesBecomeJson() {
    assertThat(finder.jsonValue("anna@example.com")).isEqualTo("\"anna@example.com\"");
    assertThat(finder.jsonValue("40")).isEqualTo("40");
    assertThat(finder.jsonValue("-1.5")).isEqualTo("-1.5");
    assertThat(finder.jsonValue("true")).isEqualTo("true");
    assertThat(finder.jsonValue("\"40\"")).isEqualTo("\"40\"");
    assertThat(finder.jsonValue("{\"sku\": \"SKU-1\"}")).isEqualTo("{\"sku\":\"SKU-1\"}");
    // Looks like JSON but isn't: searched as text
    assertThat(finder.jsonValue("{not json")).isEqualTo("\"{not json\"");
    assertThat(finder.jsonValue("say \"hi\"")).isEqualTo("\"say \\\"hi\\\"\"");
  }

  @Test
  void wildcardsTypedByTheUserAreLiteral() {
    assertThat(InstanceFinder.escapeLike("ORD-*?")).isEqualTo("ORD-\\*\\?");
    assertThat(InstanceFinder.escapeLike("a\\b")).isEqualTo("a\\\\b");
  }

  @Test
  void anInstanceIsAboutItsProcesssSubject() {
    var ids = Map.of("orderId", "ORD-1", "returnId", "RET-1");
    assertThat(InstanceFinder.subjectVariable("return-process", ids)).isEqualTo("returnId");
    assertThat(InstanceFinder.subjectVariable("shipping-process", ids)).isEqualTo("orderId");
    assertThat(InstanceFinder.subjectVariable("stock-report", Map.of("caseId", "CASE-1"))).isEqualTo("caseId");
    assertThat(InstanceFinder.subjectVariable("stock-report", Map.of())).isNull();
    assertThat(InstanceFinder.unquote("\"ORD-1\"")).isEqualTo("ORD-1");
    assertThat(InstanceFinder.unquote("42")).isEqualTo("42");
  }

  @Test
  void checksTheQueryBeforeAskingCamunda() {
    assertThatThrownBy(() -> finder.find(null, " ", Match.EXACT, null, null, 10))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("1 to 200");
    assertThatThrownBy(() -> finder.find("1abc", "x", Match.EXACT, null, null, 10))
        .hasMessageContaining("Not a variable name");
    assertThatThrownBy(() -> finder.find(null, "x", Match.EXACT, null, "nope", 10))
        .hasMessageContaining("Unknown process");
    assertThatThrownBy(() -> finder.find(null, "x".repeat(201), Match.CONTAINS, null, null, 10))
        .hasMessageContaining("1 to 200");
  }
}
