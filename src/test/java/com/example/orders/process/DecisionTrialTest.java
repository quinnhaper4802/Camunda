package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.DecisionTrial.Variable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** Which variables a decision needs, worked out from the app's own DMN files. */
class DecisionTrialTest {

  private static List<String> needs(String file, String decisionId) throws IOException {
    String xml = new String(new ClassPathResource("camunda/" + file).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return DecisionTrial.variables(xml, decisionId).stream().map(Variable::name).toList();
  }

  @Test
  void aTableNeedsWhatItsInputsRead() throws Exception {
    assertThat(needs("order-approval.dmn", "order-approval")).containsExactly("amount", "customerTier", "fraudCheck");
    assertThat(needs("order-promotions.dmn", "order-promotions")).containsExactly("customerTier", "amount", "items");
    assertThat(needs("supplier-choice.dmn", "supplier-choice")).containsExactly("ordersWaiting", "quotes");
  }

  @Test
  void aGraphNeedsWhatItsRequiredDecisionsReadButNotTheirResults() throws Exception {
    assertThat(needs("shipping-carrier.dmn", "shipping-carrier"))
        .containsExactlyInAnyOrder("items", "shippingCountry", "expressShipping");
    assertThat(needs("shipping-carrier.dmn", "parcelSize")).containsExactly("items");
    assertThat(needs("shipping-carrier.dmn", "shippingZone")).containsExactly("shippingCountry");
  }

  @Test
  void namesAreReadFromFeelExpressions() {
    assertThat(DecisionTrial.names("if fraudCheck = null then 0 else count(fraudCheck.signals)")).containsExactly("fraudCheck");
    assertThat(DecisionTrial.names("if country = null then \"DE\" else upper case(country)")).containsExactly("country");
    assertThat(DecisionTrial.names("a and not(b) or \"c and d\" = e.f.g")).containsExactly("a", "b", "e");
    assertThat(DecisionTrial.names("\"text with \\\"quotes\\\" inside\"")).isEmpty();
    assertThat(DecisionTrial.names("14.90")).isEmpty();
  }
}
