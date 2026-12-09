package com.example.orders.shipping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.Decision;
import io.camunda.client.api.search.response.DecisionDefinition;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ShippingRatesTest {

  private String xml;
  private CamundaClient camunda;
  private RateChangeRepository changes;
  private ShippingRates rates;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    xml = new String(new ClassPathResource("camunda/shipping-carrier.dmn").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
    changes = mock(RateChangeRepository.class);
    DecisionDefinition v3 = mock(DecisionDefinition.class);
    when(v3.getVersion()).thenReturn(3);
    when(v3.getDecisionKey()).thenReturn(33L);
    when(v3.getDecisionRequirementsKey()).thenReturn(30L);
    when(camunda.newDecisionDefinitionSearchRequest().filter(any(Consumer.class)).sort(any(Consumer.class))
        .page(any(Consumer.class)).send().join().items()).thenReturn(List.of(v3));
    when(camunda.newDecisionRequirementsGetXmlRequest(anyLong()).send().join()).thenReturn(xml);
    Decision v4 = mock(Decision.class);
    when(v4.getDmnDecisionId()).thenReturn("shipping-carrier");
    when(v4.getVersion()).thenReturn(4);
    when(v4.getDecisionKey()).thenReturn(44L);
    when(camunda.newDeployResourceCommand().addResourceStringUtf8(anyString(), anyString()).send().join().getDecisions())
        .thenReturn(List.of(v4));
    rates = new ShippingRates(camunda, changes);
  }

  @Test
  void theRulesOfTheCarrierTableTopToBottom() {
    List<ShippingRates.Rule> rules = ShippingRates.parse(xml);
    ShippingRates.Rule first = rules.get(0);
    assertThat(first.ruleId()).isEqualTo("Rule_DomesticExpress");
    assertThat(first.zone()).isEqualTo("DOMESTIC");
    assertThat(first.express()).isEqualTo("true");
    assertThat(first.carrier()).isEqualTo("DHL");
    assertThat(first.cost()).isEqualByComparingTo("14.90");
    assertThat(rules).extracting(ShippingRates.Rule::ruleId).contains("Rule_DomesticSmall");
    assertThat(ShippingRates.label(first)).isEqualTo("Domestic, express");
  }

  @Test
  void aChangeIsDeployedAsANewVersionWithOnlyThatRuleChanged() {
    var result = rates.update(3, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", null, null, new BigDecimal("5.25"), 3)),
        "Fuel surcharge", "anna");

    assertThat(result.version()).isEqualTo(4);
    ArgumentCaptor<String> deployed = ArgumentCaptor.forClass(String.class);
    verify(camunda.newDeployResourceCommand()).addResourceStringUtf8(deployed.capture(), eq("shipping-carrier.dmn"));
    var before = ShippingRates.parse(xml);
    var after = ShippingRates.parse(deployed.getValue());
    assertThat(after).hasSameSizeAs(before);
    for (int i = 0; i < before.size(); i++) {
      if (before.get(i).ruleId().equals("Rule_DomesticSmall")) {
        assertThat(after.get(i).cost()).isEqualByComparingTo("5.25");
        assertThat(after.get(i).days()).isEqualTo(3);
        assertThat(after.get(i).carrier()).isEqualTo(before.get(i).carrier());
      } else {
        assertThat(after.get(i)).isEqualTo(before.get(i));
      }
    }
    // The other decisions of the graph are still there
    assertThat(deployed.getValue()).contains("id=\"parcelSize\"", "id=\"shippingZone\"");
    ArgumentCaptor<RateChangeEntity> saved = ArgumentCaptor.forClass(RateChangeEntity.class);
    verify(changes).save(saved.capture());
    assertThat(saved.getValue().getSummary()).isEqualTo("Domestic, small: cost 4.50 -> 5.25, days 2 -> 3");
    assertThat(saved.getValue().getOperator()).isEqualTo("anna");
    // Until the search shows version 4, the app answers with what it deployed
    assertThat(rates.current().version()).isEqualTo(4);
  }

  @Test
  void aChangeOnAnOlderVersionNothingChangedOrBadValuesAreRefused() {
    assertThatThrownBy(() -> rates.update(2, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", null, null, BigDecimal.ONE, null)), null, "anna"))
        .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    assertThatThrownBy(() -> rates.update(3, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", "DPD", null, new BigDecimal("4.5"), 2)), null, "anna"))
        .hasMessageContaining("Nothing changed");
    assertThatThrownBy(() -> rates.update(3, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", "DPD\"><x", null, null, null)), null, "anna"))
        .hasMessageContaining("carrier and service");
    assertThatThrownBy(() -> rates.update(3, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", null, null, new BigDecimal("1.005"), null)), null, "anna"))
        .hasMessageContaining("0.00 to 999.99");
    assertThatThrownBy(() -> rates.update(3, List.of(new ShippingRates.RuleChange("Rule_DomesticSmall", null, null, null, 0)), null, "anna"))
        .hasMessageContaining("delivery days");
    assertThatThrownBy(() -> rates.update(3, List.of(new ShippingRates.RuleChange("Rule_Nope", null, null, BigDecimal.ONE, null)), null, "anna"))
        .hasMessageContaining("No rule Rule_Nope");
    verify(changes, never()).save(any());
  }
}
