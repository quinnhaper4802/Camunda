package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.ModelCheck.Finding;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModelCheckTest {

  private static String bpmn(String body, String messages) {
    return """
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:zeebe="http://camunda.org/schema/zeebe/1.0" id="D">
          <bpmn:process id="p" isExecutable="true">%s</bpmn:process>%s
        </bpmn:definitions>""".formatted(body, messages);
  }

  private static List<Finding> check(String xml, Set<String> decisions, Set<String> workers) {
    return ModelCheck.check(Map.of("p.bpmn", xml), decisions, workers).findings();
  }

  private static List<String> rules(List<Finding> f) {
    return f.stream().map(x -> x.rule() + ":" + (x.elementId() == null ? "-" : x.elementId())).toList();
  }

  @Test
  void theAppsOwnModelsHaveNoErrors() throws Exception {
    var report = new ModelCheck().report();
    assertThat(report.files()).contains("order-process.bpmn", "feedback-process.bpmn", "waitlist-process.bpmn");
    assertThat(report.processes()).isGreaterThanOrEqualTo(10);
    assertThat(report.findings()).filteredOn(f -> f.severity().equals(ModelCheck.ERROR)).isEmpty();
    // shipping-carrier's parcelSize and shippingZone are required by its top decision: called through it
    assertThat(report.findings()).noneMatch(f -> "parcelSize".equals(f.elementId()));
    assertThat(report.workers()).isGreaterThan(30);
    assertThat(ModelCheck.workerTypes("com.example.orders")).contains("ship-order", "waitlist-notify", "feedback-ask");
  }

  @Test
  void aJobTypeWithoutWorkerAndAWorkerWithoutJob() {
    String xml = bpmn("""
        <bpmn:startEvent id="s"><bpmn:outgoing>f1</bpmn:outgoing></bpmn:startEvent>
        <bpmn:serviceTask id="t" name="Charge"><bpmn:extensionElements><zeebe:taskDefinition type="charge" /></bpmn:extensionElements>
          <bpmn:incoming>f1</bpmn:incoming><bpmn:outgoing>f2</bpmn:outgoing></bpmn:serviceTask>
        <bpmn:serviceTask id="rest" name="Call API"><bpmn:extensionElements><zeebe:taskDefinition type="io.camunda:http-json:1" /></bpmn:extensionElements>
          <bpmn:incoming>f2</bpmn:incoming><bpmn:outgoing>f3</bpmn:outgoing></bpmn:serviceTask>
        <bpmn:endEvent id="e"><bpmn:incoming>f3</bpmn:incoming></bpmn:endEvent>
        <bpmn:sequenceFlow id="f1" sourceRef="s" targetRef="t" /><bpmn:sequenceFlow id="f2" sourceRef="t" targetRef="rest" />
        <bpmn:sequenceFlow id="f3" sourceRef="rest" targetRef="e" />""", "");
    var f = check(xml, Set.of(), Set.of("old-type"));
    assertThat(rules(f)).containsExactly("NO_WORKER:t", "UNUSED_WORKER:-"); // connectors need no worker of the app
    assertThat(f.get(0).elementName()).isEqualTo("Charge");
    assertThat(check(xml, Set.of(), Set.of("charge"))).isEmpty();
  }

  @Test
  void gatewaysFlowsAndDeadEnds() {
    String xml = bpmn("""
        <bpmn:startEvent id="s"><bpmn:outgoing>f1</bpmn:outgoing></bpmn:startEvent>
        <bpmn:exclusiveGateway id="g" name="Big?"><bpmn:incoming>f1</bpmn:incoming><bpmn:outgoing>yes</bpmn:outgoing><bpmn:outgoing>no</bpmn:outgoing></bpmn:exclusiveGateway>
        <bpmn:endEvent id="e1"><bpmn:incoming>yes</bpmn:incoming></bpmn:endEvent>
        <bpmn:manualTask id="m" name="Look"><bpmn:incoming>no</bpmn:incoming></bpmn:manualTask>
        <bpmn:manualTask id="lost" name="Never" />
        <bpmn:boundaryEvent id="b" name="Late" attachedToRef="m"><bpmn:timerEventDefinition /></bpmn:boundaryEvent>
        <bpmn:sequenceFlow id="f1" sourceRef="s" targetRef="g" />
        <bpmn:sequenceFlow id="yes" sourceRef="g" targetRef="e1"><bpmn:conditionExpression>=big</bpmn:conditionExpression></bpmn:sequenceFlow>
        <bpmn:sequenceFlow id="no" sourceRef="g" targetRef="m" />""", "");
    var f = check(xml, Set.of(), Set.of());
    assertThat(rules(f)).containsExactlyInAnyOrder("FLOW_WITHOUT_CONDITION:g", "NO_DEFAULT_FLOW:g", "DEAD_END:b",
        "UNREACHABLE:lost", "IMPLICIT_END:m", "IMPLICIT_END:lost");
    assertThat(f).filteredOn(x -> x.rule().equals("FLOW_WITHOUT_CONDITION")).first()
        .satisfies(x -> assertThat(x.message()).contains("\"Look\""));
    assertThat(f.get(0).severity()).isEqualTo(ModelCheck.ERROR);
  }

  @Test
  void messagesDecisionsAndCalledProcesses() {
    String xml = bpmn("""
        <bpmn:startEvent id="s" name="Ordered"><bpmn:outgoing>f1</bpmn:outgoing><bpmn:messageEventDefinition messageRef="m_start" /></bpmn:startEvent>
        <bpmn:receiveTask id="r" name="Wait" messageRef="m_nokey"><bpmn:incoming>f1</bpmn:incoming><bpmn:outgoing>f2</bpmn:outgoing></bpmn:receiveTask>
        <bpmn:intermediateCatchEvent id="c" name="Paid"><bpmn:incoming>f2</bpmn:incoming><bpmn:outgoing>f3</bpmn:outgoing><bpmn:messageEventDefinition messageRef="m_ok" /></bpmn:intermediateCatchEvent>
        <bpmn:businessRuleTask id="d" name="Decide"><bpmn:extensionElements><zeebe:calledDecision decisionId="missing" resultVariable="x" /></bpmn:extensionElements>
          <bpmn:incoming>f3</bpmn:incoming><bpmn:outgoing>f4</bpmn:outgoing></bpmn:businessRuleTask>
        <bpmn:callActivity id="ca" name="Ship"><bpmn:extensionElements><zeebe:calledElement processId="nowhere" /></bpmn:extensionElements>
          <bpmn:incoming>f4</bpmn:incoming><bpmn:outgoing>f5</bpmn:outgoing></bpmn:callActivity>
        <bpmn:intermediateCatchEvent id="u"><bpmn:incoming>f5</bpmn:incoming><bpmn:outgoing>f6</bpmn:outgoing><bpmn:messageEventDefinition messageRef="m_gone" /></bpmn:intermediateCatchEvent>
        <bpmn:endEvent id="e"><bpmn:incoming>f6</bpmn:incoming></bpmn:endEvent>
        <bpmn:sequenceFlow id="f1" sourceRef="s" targetRef="r" /><bpmn:sequenceFlow id="f2" sourceRef="r" targetRef="c" />
        <bpmn:sequenceFlow id="f3" sourceRef="c" targetRef="d" /><bpmn:sequenceFlow id="f4" sourceRef="d" targetRef="ca" />
        <bpmn:sequenceFlow id="f5" sourceRef="ca" targetRef="u" /><bpmn:sequenceFlow id="f6" sourceRef="u" targetRef="e" />""", """
        <bpmn:message id="m_start" name="Ordered" />
        <bpmn:message id="m_nokey" name="NoKey" />
        <bpmn:message id="m_ok" name="Paid"><bpmn:extensionElements><zeebe:subscription correlationKey="=orderId" /></bpmn:extensionElements></bpmn:message>""");
    var f = check(xml, Set.of("unused"), Set.of());
    // A message start event needs no key; a waiting step does
    assertThat(rules(f)).containsExactlyInAnyOrder("NO_CORRELATION_KEY:r", "UNKNOWN_DECISION:d", "UNKNOWN_PROCESS:ca",
        "UNKNOWN_MESSAGE:u", "NO_NAME:u", "DECISION_NOT_CALLED:unused");
    assertThat(f).extracting(Finding::severity).containsSubsequence("ERROR", "INFO");
  }
}
