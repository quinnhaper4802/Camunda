package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.TimerSchedule.Def;
import com.example.orders.process.TimerSchedule.Kind;
import com.example.orders.process.TimerSchedule.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Working out when a timer fires: its expression, the element it waits on, and the time since. */
class TimerScheduleTest {

  private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

  @Test
  void evaluatesLiteralsVariablesAndJoinedTexts() {
    Map<String, String> vars = Map.of("approvalEscalateAfter", "\"PT5M\"", "approvalRemindEvery", "\"PT2M\"",
        "backorderUntil", "\"2026-12-10T08:00:00Z\"");
    assertThat(TimerSchedule.evaluate("PT10M", vars)).isEqualTo("PT10M");
    assertThat(TimerSchedule.evaluate("=approvalEscalateAfter", vars)).isEqualTo("PT5M");
    assertThat(TimerSchedule.evaluate("=\"R3/\" + approvalRemindEvery", vars)).isEqualTo("R3/PT2M");
    assertThat(TimerSchedule.evaluate("=backorderUntil", vars)).isEqualTo("2026-12-10T08:00:00Z");
    assertThat(TimerSchedule.evaluate("=missing", vars)).isNull();
    assertThat(TimerSchedule.evaluate("=now() + duration(\"PT1H\")", vars)).isNull();
    assertThat(TimerSchedule.identifiers("=\"R3/\" + approvalRemindEvery")).containsExactly("approvalRemindEvery");
  }

  @Test
  void findsTheTimersOfAProcessAndWhatTheyWaitOn() {
    String xml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" id="d" targetNamespace="t">
          <bpmn:process id="p" isExecutable="true">
            <bpmn:startEvent id="Every5"><bpmn:timerEventDefinition><bpmn:timeCycle>R/PT5M</bpmn:timeCycle></bpmn:timerEventDefinition></bpmn:startEvent>
            <bpmn:userTask id="Approve" name="Approve order" />
            <bpmn:boundaryEvent id="Remind" name="Remind" cancelActivity="false" attachedToRef="Approve">
              <bpmn:timerEventDefinition><bpmn:timeCycle>="R3/" + every</bpmn:timeCycle></bpmn:timerEventDefinition>
            </bpmn:boundaryEvent>
            <bpmn:boundaryEvent id="Deadline" attachedToRef="Approve">
              <bpmn:timerEventDefinition><bpmn:timeDuration>PT1H</bpmn:timeDuration></bpmn:timerEventDefinition>
            </bpmn:boundaryEvent>
            <bpmn:intermediateCatchEvent id="Wait" name="Wait">
              <bpmn:timerEventDefinition><bpmn:timeDate>=until</bpmn:timeDate></bpmn:timerEventDefinition>
            </bpmn:intermediateCatchEvent>
          </bpmn:process>
        </bpmn:definitions>
        """;
    var defs = TimerSchedule.defs(BpmnModel.parse(xml));
    assertThat(defs).extracting(Def::elementId).containsExactly("Every5", "Remind", "Deadline", "Wait");
    assertThat(defs).extracting(Def::kind).containsExactly(Kind.START, Kind.BOUNDARY, Kind.BOUNDARY, Kind.CATCH);
    assertThat(defs).extracting(Def::interrupting).containsExactly(false, false, true, true);
    assertThat(defs).extracting(Def::waitsOn).containsExactly(null, "Approve", "Approve", "Wait");
    assertThat(defs.get(1).waitsOnName()).isEqualTo("Approve order");
    assertThat(defs).extracting(Def::type).containsExactly("timeCycle", "timeCycle", "timeDuration", "timeDate");
    assertThat(defs.get(1).expression()).isEqualTo("=\"R3/\" + every");
  }

  private static Def def(Kind kind, boolean interrupting, String type) {
    return new Def("T", "Timer", kind, interrupting, "A", "Activity", type, "=x");
  }

  private static TimerSchedule.Timer timer(Def def, String value, Duration ago) {
    return TimerSchedule.timer("p", 1, 7L, null, null, def, value, NOW.minus(ago), NOW);
  }

  @Test
  void dueTimesAndStatuses() {
    var waiting = timer(def(Kind.BOUNDARY, true, "timeDuration"), "PT10M", Duration.ofMinutes(4));
    assertThat(waiting.status()).isEqualTo(Status.WAITING);
    assertThat(waiting.dueAt()).isEqualTo(NOW.plus(Duration.ofMinutes(6)));

    var late = timer(def(Kind.CATCH, true, "timeDuration"), "PT10M", Duration.ofMinutes(11));
    assertThat(late.status()).isEqualTo(Status.LATE);

    // A non-interrupting one-off timer fired and the activity goes on
    assertThat(timer(def(Kind.BOUNDARY, false, "timeDuration"), "PT5M", Duration.ofMinutes(7)).status())
        .isEqualTo(Status.FIRED);

    var cycle = timer(def(Kind.BOUNDARY, false, "timeCycle"), "R3/PT2M", Duration.ofMinutes(5));
    assertThat(cycle.status()).isEqualTo(Status.WAITING);
    assertThat(cycle.fired()).isEqualTo(2);
    assertThat(cycle.dueAt()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
    assertThat(timer(def(Kind.BOUNDARY, false, "timeCycle"), "R3/PT2M", Duration.ofMinutes(7)).status())
        .isEqualTo(Status.DONE);

    var date = timer(def(Kind.CATCH, true, "timeDate"), "2026-12-10T08:00:00Z", Duration.ofHours(2));
    assertThat(date.dueAt()).isEqualTo(Instant.parse("2026-12-10T08:00:00Z"));
    assertThat(timer(def(Kind.CATCH, true, "timeDuration"), "P1DT2H", Duration.ofHours(1)).dueAt())
        .isEqualTo(NOW.plus(Duration.ofHours(25)));

    assertThat(timer(def(Kind.CATCH, true, "timeDuration"), null, Duration.ofMinutes(1)).status()).isEqualTo(Status.UNKNOWN);
    assertThat(timer(def(Kind.CATCH, true, "timeDuration"), "soon", Duration.ofMinutes(1)).status()).isEqualTo(Status.UNKNOWN);
  }
}
