package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.DeployedResources.AppFile;
import com.example.orders.process.DeployedResources.Deployed;
import com.example.orders.process.DeployedResources.Match;
import com.example.orders.process.DeployedResources.Ref;
import com.example.orders.process.DeployedResources.Type;
import com.example.orders.process.DeployedResources.Version;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeployedResourcesTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private final List<AppFile> files = DeployedResources.appFiles(JSON);

  private String content(String name) {
    return files.stream().filter(f -> f.name().equals(name)).findFirst().orElseThrow().content();
  }

  @Test
  void theAppsFilesAreKnownByTheIdInsideThem() {
    assertThat(files).extracting(f -> f.type() + " " + f.id()).contains("PROCESS order-process",
        "PROCESS support-case", "PROCESS support-case-ai", "DECISION Definitions_ShippingCarrier", "FORM approve-order", "FORM inspect-return")
        .doesNotHaveDuplicates();
  }

  @Test
  void whatAProcessUsesIsReadFromItsBpmn() {
    assertThat(DeployedResources.uses(content("order-process.bpmn")))
        .contains(new Ref(Type.PROCESS, "shipping-process"), new Ref(Type.FORM, "approve-order"));
    assertThat(DeployedResources.formSteps(content("order-process.bpmn")))
        .containsEntry("approve-order", List.of("UserTask_ApproveOrder"));
    assertThat(DeployedResources.formSteps(content("shipping-process.bpmn"))).isEmpty();
  }

  @Test
  void aDecisionModelIsUsedThroughOneOfItsDecisions() {
    Deployed process = new Deployed(Type.PROCESS, "p", "P", List.of(), List.of(),
        List.of(new Ref(Type.DECISION, "pick")), List.of(), null, Match.NOT_IN_APP, null);
    Deployed model = new Deployed(Type.DECISION, "Definitions_1", "M", List.of(), List.of("pick", "other"),
        List.of(), List.of(), null, Match.NOT_IN_APP, null);
    Deployed sameIdOtherType = new Deployed(Type.FORM, "pick", "F", List.of(), List.of(), List.of(), List.of(), null,
        Match.NOT_IN_APP, null);
    assertThat(DeployedResources.usedBy(List.of(process, model, sameIdOtherType)))
        .extracting(Deployed::usedBy).containsExactly(List.of(), List.of("p"), List.of());
  }

  @Test
  void theNewestVersionIsComparedWithTheAppsFile() {
    List<Version> versions = List.of(new Version(3, 30L, "x.bpmn", null, "ACTIVE"), new Version(2, 20L, "x.bpmn", null, "ACTIVE"));
    assertThat(DeployedResources.match(true, true, 3, versions)).isEqualTo(Match.SAME);
    assertThat(DeployedResources.match(true, true, 2, versions)).isEqualTo(Match.OLDER);
    assertThat(DeployedResources.match(true, true, null, versions)).isEqualTo(Match.DIFFERENT);
    assertThat(DeployedResources.match(true, false, null, versions)).isEqualTo(Match.UNKNOWN);
    assertThat(DeployedResources.match(false, true, null, versions)).isEqualTo(Match.NOT_IN_APP);
  }

  @Test
  void lineEndsAndJsonLayoutAreNotADifference() {
    DeployedResources resources = new DeployedResources(null, JSON);
    assertThat(resources.same(Type.PROCESS, "<a>\r\n</a>\r\n", "<a>\n</a>")).isTrue();
    assertThat(resources.same(Type.PROCESS, "<a> </a>", "<a></a>")).isFalse();
    assertThat(resources.same(Type.FORM, "{\"a\":1, \"b\":2}", "{\"b\":2,\"a\":1}")).isTrue();
    assertThat(resources.same(Type.FORM, "{\"a\":1}", "{\"a\":2}")).isFalse();
  }

  @Test
  void theFileNameHasTheVersionAndNothingThatCouldBeAPath() {
    assertThat(DeployedResources.fileName("order-process", 18, Type.PROCESS)).isEqualTo("order-process-v18.bpmn");
    assertThat(DeployedResources.fileName("../a b\"", 1, Type.FORM)).isEqualTo(".._a_b_-v1.form");
  }
}
