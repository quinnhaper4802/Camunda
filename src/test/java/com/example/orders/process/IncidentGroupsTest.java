package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orders.process.IncidentGroups.Group;
import com.example.orders.process.IncidentGroups.Item;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class IncidentGroupsTest {

  private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");

  private static Item item(long key, String process, String element, String type, String message, Duration ago) {
    return new Item(key, process, 1L, 1000 + key, element, type, message, NOW.minus(ago), 5000 + key);
  }

  @Test
  void theCauseLeavesOutWhatDiffersPerInstance() {
    assertThat(IncidentGroups.cause("Shipping provider unavailable")).isEqualTo("Shipping provider unavailable");
    assertThat(IncidentGroups.cause("No stock for order ORD-0A9B03E7 (item 2251799813685675)"))
        .isEqualTo("No stock for order <id> (item <n>)");
    assertThat(IncidentGroups.cause("Document 3f2b8c1e-1d2a-4b3c-9e8f-0a1b2c3d4e5f not found"))
        .isEqualTo("Document <id> not found");
    assertThat(IncidentGroups.cause("org.example.Boom: The given id must not be null\r\n\tat org.example.A.b(A.java:12)"))
        .isEqualTo("org.example.Boom: The given id must not be null");
    // short numbers and words with a dash are part of the reason
    assertThat(IncidentGroups.cause("HTTP 503 from carrier-api")).isEqualTo("HTTP 503 from carrier-api");
    assertThat(IncidentGroups.cause("  ")).isEqualTo("(no message)");
    assertThat(IncidentGroups.cause(null)).isEqualTo("(no message)");
    assertThat(IncidentGroups.cause("x".repeat(500))).hasSize(IncidentGroups.MAX_CAUSE).endsWith("…");
  }

  @Test
  void incidentsWithTheSameCauseMakeOneGroup() {
    List<Group> groups = IncidentGroups.group(List.of(
        item(1, "shipping-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Shipping provider unavailable", Duration.ofDays(3)),
        item(2, "shipping-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Shipping provider unavailable", Duration.ofHours(2)),
        item(3, "shipping-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Shipping provider unavailable", Duration.ofDays(1).plusHours(1)),
        item(4, "shipping-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Boom for ORD-1234ABCD\n\tat x", Duration.ofHours(1)),
        item(5, "shipping-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Boom for ORD-9999FFFF\r\n\tat y", Duration.ofMinutes(5)),
        // the same message at another step, in another process or of another type is another cause
        item(6, "order-process", "Task_ShipOrder", "JOB_NO_RETRIES", "Shipping provider unavailable", Duration.ofDays(2)),
        item(7, "shipping-process", "Task_Other", "JOB_NO_RETRIES", "Shipping provider unavailable", Duration.ofDays(2)),
        item(8, "shipping-process", "Task_ShipOrder", "IO_MAPPING_ERROR", "Shipping provider unavailable", Duration.ofDays(2))),
        NOW);

    assertThat(groups).hasSize(5);
    Group outage = groups.get(0);
    assertThat(outage.count()).isEqualTo(3);
    assertThat(outage.cause()).isEqualTo("Shipping provider unavailable");
    assertThat(outage.last24h()).isEqualTo(1);
    assertThat(outage.oldest()).isEqualTo(NOW.minus(Duration.ofDays(3)));
    assertThat(outage.newest()).isEqualTo(NOW.minus(Duration.ofHours(2)));
    assertThat(outage.sampleIncidentKey()).isEqualTo(2);
    assertThat(outage.sampleJobKey()).isEqualTo(5002L);
    assertThat(outage.subjects()).extracting(IncidentGroups.Subject::incidentKey).containsExactly(1L, 3L, 2L);

    Group boom = groups.get(1);
    assertThat(boom.count()).isEqualTo(2);
    assertThat(boom.cause()).isEqualTo("Boom for <id>");
    assertThat(boom.sampleMessage()).isEqualTo("Boom for ORD-9999FFFF\n  at y");
    assertThat(boom.last24h()).isEqualTo(2);

    // single incidents: the newest first
    assertThat(groups.subList(2, 5)).allMatch(g -> g.count() == 1);
    assertThat(groups.stream().map(Group::id).distinct()).hasSize(5);
    assertThat(groups.stream().mapToInt(Group::count).sum()).isEqualTo(8);
  }

  @Test
  void aLongMessageIsShortenedInTheSample() {
    List<Group> groups = IncidentGroups.group(List.of(
        item(1, "p", "e", "JOB_NO_RETRIES", "y".repeat(5000), Duration.ofMinutes(1))), NOW);
    assertThat(groups.get(0).sampleMessage()).hasSize(IncidentGroups.MAX_SAMPLE);
  }
}
