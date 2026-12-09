package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.MatchedDecisionRule;
import io.camunda.client.api.search.response.DecisionDefinition;
import io.camunda.client.api.search.response.DecisionInstance;
import io.camunda.client.api.search.response.DecisionInstanceState;
import io.camunda.client.api.search.response.SearchResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class DecisionInsightsTest {

  private static String dmn(String file) throws Exception {
    return new String(new ClassPathResource("camunda/" + file).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
  }

  @Test
  void theTableOfOneDecisionInAGraph() throws Exception {
    var table = DecisionInsights.table(dmn("shipping-carrier.dmn"), "shippingZone");
    assertThat(table.hitPolicy()).isEqualTo("FIRST");
    assertThat(table.inputLabels()).containsExactly("Destination country");
    assertThat(table.rules()).extracting(DecisionInsights.Row::ruleId)
        .containsExactly("Rule_ZoneDomestic", "Rule_ZoneEu", "Rule_ZoneWorld");
    assertThat(table.rules().get(2).inputs()).containsExactly("-");
    assertThat(table.rules().get(0).outputs()).containsExactly("\"DOMESTIC\"");
  }

  @Test
  @SuppressWarnings("unchecked")
  void ruleHitsNoMatchFailuresAndRulesOfOlderVersions() throws Exception {
    CamundaClient camunda = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
    DecisionDefinition zone = mock(DecisionDefinition.class);
    when(zone.getDmnDecisionId()).thenReturn("shippingZone");
    when(zone.getDmnDecisionName()).thenReturn("Shipping zone");
    when(zone.getVersion()).thenReturn(5);
    when(camunda.newDecisionDefinitionSearchRequest().sort(any(Consumer.class)).page(any(Consumer.class)).send().join().items())
        .thenReturn(List.of(zone));
    when(camunda.newDecisionRequirementsGetXmlRequest(anyLong()).send().join()).thenReturn(dmn("shipping-carrier.dmn"));

    List<DecisionInstance> latest = List.of(
        evaluation("1", 5, DecisionInstanceState.EVALUATED, "\"DOMESTIC\""),
        evaluation("2", 5, DecisionInstanceState.EVALUATED, "\"DOMESTIC\""),
        evaluation("3", 4, DecisionInstanceState.EVALUATED, "\"EU\""),
        evaluation("4", 5, DecisionInstanceState.EVALUATED, "null"),
        evaluation("5", 5, DecisionInstanceState.FAILED, null));
    SearchResponse<DecisionInstance> sample = mock(SearchResponse.class);
    when(sample.items()).thenReturn(latest);
    when(camunda.newDecisionInstanceSearchRequest().filter(any(Consumer.class)).sort(any(Consumer.class)).page(any(Consumer.class))
        .send().join()).thenReturn(sample);
    // The full evaluations, with their matched rules
    mockGet(camunda, latest.get(0), "Rule_ZoneDomestic");
    mockGet(camunda, latest.get(1), "Rule_ZoneDomestic");
    mockGet(camunda, latest.get(2), "Rule_ZoneEuOld");
    mockGet(camunda, latest.get(3));

    var insight = new DecisionInsights(camunda).insight("shippingZone", 5);

    assertThat(insight.sampled()).isEqualTo(5);
    assertThat(insight.rules()).extracting(DecisionInsights.TableRule::hits).containsExactly(2, 0, 0);
    assertThat(insight.olderRuleHits()).containsEntry("Rule_ZoneEuOld", 1);
    assertThat(insight.noMatch()).isEqualTo(1);
    assertThat(insight.failures()).hasSize(1);
    assertThat(insight.failures().get(0).message()).isEqualTo("boom");
    assertThat(insight.sampledVersions()).containsEntry(5, 4).containsEntry(4, 1);
    assertThat(insight.results().get(0)).isEqualTo(new DecisionInsights.ResultCount("\"DOMESTIC\"", 2));
  }

  private static DecisionInstance evaluation(String id, int version, DecisionInstanceState state, String result) {
    DecisionInstance d = mock(DecisionInstance.class);
    when(d.getDecisionInstanceId()).thenReturn(id);
    when(d.getDecisionDefinitionVersion()).thenReturn(version);
    when(d.getState()).thenReturn(state);
    when(d.getResult()).thenReturn(result);
    when(d.getEvaluationDate()).thenReturn(OffsetDateTime.parse("2026-12-09T12:00:00Z").minusMinutes(Long.parseLong(id)));
    when(d.getEvaluationFailure()).thenReturn(state == DecisionInstanceState.FAILED ? "boom" : null);
    return d;
  }

  private static void mockGet(CamundaClient camunda, DecisionInstance search, String... ruleIds) {
    int version = search.getDecisionDefinitionVersion();
    String result = search.getResult();
    String id = search.getDecisionInstanceId();
    DecisionInstance full = mock(DecisionInstance.class);
    when(full.getDecisionDefinitionVersion()).thenReturn(version);
    when(full.getState()).thenReturn(DecisionInstanceState.EVALUATED);
    when(full.getResult()).thenReturn(result);
    List<MatchedDecisionRule> rules = new java.util.ArrayList<>();
    for (String ruleId : ruleIds) {
      MatchedDecisionRule rule = mock(MatchedDecisionRule.class);
      when(rule.getRuleId()).thenReturn(ruleId);
      rules.add(rule);
    }
    when(full.getMatchedRules()).thenReturn(rules);
    when(camunda.newDecisionInstanceGetRequest(eq(id)).send().toCompletableFuture())
        .thenReturn(CompletableFuture.completedFuture(full));
  }
}
