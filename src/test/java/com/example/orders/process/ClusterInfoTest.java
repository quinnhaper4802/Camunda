package com.example.orders.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.PartitionBrokerHealth;
import io.camunda.client.api.response.PartitionBrokerRole;
import io.camunda.client.api.response.PartitionInfo;
import io.camunda.client.api.response.Topology;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading the topology: leaders per partition, unhealthy replicas, missing brokers, version drift. */
class ClusterInfoTest {

  private static PartitionInfo partition(int id, PartitionBrokerRole role, PartitionBrokerHealth health) {
    PartitionInfo p = mock(PartitionInfo.class);
    when(p.getPartitionId()).thenReturn(id);
    when(p.getRole()).thenReturn(role);
    when(p.isLeader()).thenReturn(role == PartitionBrokerRole.LEADER);
    when(p.getHealth()).thenReturn(health);
    return p;
  }

  private static BrokerInfo broker(int nodeId, String version, PartitionInfo... partitions) {
    BrokerInfo b = mock(BrokerInfo.class);
    when(b.getNodeId()).thenReturn(nodeId);
    when(b.getAddress()).thenReturn("broker-" + nodeId + ":26501");
    when(b.getVersion()).thenReturn(version);
    when(b.getPartitions()).thenReturn(List.of(partitions));
    return b;
  }

  private static Topology topology(int clusterSize, int partitions, int replication, String gateway,
      BrokerInfo... brokers) {
    Topology t = mock(Topology.class);
    when(t.getBrokers()).thenReturn(List.of(brokers));
    when(t.getClusterSize()).thenReturn(clusterSize);
    when(t.getPartitionsCount()).thenReturn(partitions);
    when(t.getReplicationFactor()).thenReturn(replication);
    when(t.getGatewayVersion()).thenReturn(gateway);
    return t;
  }

  private static ClusterInfo.Client client(String version) {
    return new ClusterInfo.Client(version, "http://localhost:8080", "http://localhost:26500", "<default>", 1, 32,
        "PT5M", "PT0.1S", "PT10S", false, "PT1H");
  }

  @Test
  void aSingleLaptopNodeIsHealthyWithAnInfoAboutReplication() {
    Topology t = topology(1, 1, 1, "8.8.49",
        broker(0, "8.8.49", partition(1, PartitionBrokerRole.LEADER, PartitionBrokerHealth.HEALTHY)));
    var brokers = ClusterInfo.brokers(t);
    var partitions = ClusterInfo.partitions(t);

    assertThat(brokers).singleElement().satisfies(b -> {
      assertThat(b.leaderOf()).isEqualTo(1);
      assertThat(b.healthy()).isTrue();
    });
    assertThat(partitions).singleElement().satisfies(p -> {
      assertThat(p.leaderNodeId()).isZero();
      assertThat(p.healthy()).isTrue();
    });
    assertThat(ClusterInfo.warnings("UP", t, brokers, partitions, client("8.8.49")))
        .extracting(ClusterInfo.Warning::level).containsExactly("info");
  }

  @Test
  void aLostBrokerLeavesAPartitionWithoutLeaderAndOneThatNoBrokerReports() {
    // 3 brokers, 3 partitions, replication 2; broker 2 is gone: partition 3 lost its leader,
    // and broker 1 reports partition 2 as unhealthy; broker 1 runs an older version
    Topology t = topology(3, 3, 2, "8.8.49",
        broker(0, "8.8.49", partition(1, PartitionBrokerRole.LEADER, PartitionBrokerHealth.HEALTHY),
            partition(3, PartitionBrokerRole.FOLLOWER, PartitionBrokerHealth.HEALTHY)),
        broker(1, "8.8.48", partition(1, PartitionBrokerRole.FOLLOWER, PartitionBrokerHealth.HEALTHY),
            partition(2, PartitionBrokerRole.LEADER, PartitionBrokerHealth.UNHEALTHY)));
    var brokers = ClusterInfo.brokers(t);
    var partitions = ClusterInfo.partitions(t);

    assertThat(partitions).extracting(ClusterInfo.Partition::partitionId).containsExactly(1, 2, 3);
    assertThat(partitions).extracting(ClusterInfo.Partition::leaderNodeId).containsExactly(0, 1, null);
    assertThat(partitions).extracting(ClusterInfo.Partition::healthy).containsExactly(true, false, false);
    assertThat(brokers).extracting(ClusterInfo.Broker::healthy).containsExactly(true, false);

    var warnings = ClusterInfo.warnings("UP", t, brokers, partitions, client("8.7.3"));
    assertThat(warnings).extracting(ClusterInfo.Warning::text).anyMatch(s -> s.startsWith("Partition 3 has no leader"))
        .anyMatch(s -> s.startsWith("Partition 2 has an unhealthy replica"))
        .anyMatch(s -> s.startsWith("1 of 3 brokers"))
        .anyMatch(s -> s.startsWith("Broker 1 runs 8.8.48"))
        .anyMatch(s -> s.contains("client is 8.7.3"))
        .noneMatch(s -> s.startsWith("Replication factor 1"));
  }

  @Test
  void minorVersion() {
    assertThat(ClusterInfo.minor("8.8.49")).isEqualTo("8.8");
    assertThat(ClusterInfo.minor("8.9.0-alpha1")).isEqualTo("8.9");
  }
}
