package com.example.orders.process;

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientConfiguration;
import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.PartitionBrokerHealth;
import io.camunda.client.api.response.PartitionBrokerRole;
import io.camunda.client.api.response.PartitionInfo;
import io.camunda.client.api.response.StatusResponse;
import io.camunda.client.api.response.Topology;
import io.camunda.client.api.statistics.response.UsageMetricsStatisticsItem;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * What the app is connected to: the cluster's status and topology (brokers, partitions, leaders,
 * health, versions), how much it was used (process instances, decision instances, assignees), and
 * the client settings the app's job workers run with.
 */
@Service
public class ClusterInfo {

  private static final Logger LOG = LoggerFactory.getLogger(ClusterInfo.class);
  private static final Duration CACHE = Duration.ofSeconds(5);
  static final String CLIENT_VERSION = versionOf(CamundaClient.class);

  private final CamundaClient camunda;
  private volatile Report cached;

  public ClusterInfo(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public record Partition(int partitionId, Integer leaderNodeId, List<Replica> replicas, boolean healthy) {}

  public record Replica(int nodeId, String role, String health) {}

  public record Broker(int nodeId, String address, String version, int leaderOf, int partitions, boolean healthy) {}

  public record Usage(String period, Instant from, Instant to, long processInstances, long decisionInstances,
      long assignees) {}

  public record Client(String version, String restAddress, String grpcAddress, String defaultTenantId,
      int executionThreads, int maxJobsActive, String jobTimeout, String pollInterval, String requestTimeout,
      boolean streamEnabled, String messageTimeToLive) {}

  public record Warning(String level, String text) {}

  public record Report(Instant at, boolean reachable, String status, long latencyMs, String error,
      Integer clusterSize, Integer partitionsCount, Integer replicationFactor, String gatewayVersion,
      List<Broker> brokers, List<Partition> partitions, List<Usage> usage, Client client, List<Warning> warnings) {}

  public Report report() {
    Report c = cached;
    if (c != null && c.at().plus(CACHE).isAfter(Instant.now())) {
      return c;
    }
    Report fresh = load();
    cached = fresh;
    return fresh;
  }

  Report load() {
    Client client = client(camunda.getConfiguration());
    long started = System.nanoTime();
    Topology topology;
    String status;
    try {
      topology = camunda.newTopologyRequest().send().join();
      status = statusOf(() -> camunda.newStatusRequest().send().join());
    } catch (RuntimeException e) {
      LOG.warn("Camunda is not reachable: {}", e.getMessage());
      return new Report(Instant.now(), false, "DOWN", millisSince(started), rootMessage(e), null, null, null, null,
          List.of(), List.of(), List.of(), client,
          List.of(new Warning("bad", "Camunda doesn't answer at " + client.restAddress()
              + ". Job workers get no jobs and new orders can't start until it's back.")));
    }
    long latency = millisSince(started);
    List<Usage> usage = usage();
    List<Broker> brokers = brokers(topology);
    List<Partition> partitions = partitions(topology);
    return new Report(Instant.now(), true, status, latency, null, topology.getClusterSize(),
        topology.getPartitionsCount(), topology.getReplicationFactor(), topology.getGatewayVersion(), brokers,
        partitions, usage, client, warnings(status, topology, brokers, partitions, client));
  }

  private static String statusOf(Supplier<StatusResponse> request) {
    try {
      return request.get().getStatus().name();
    } catch (RuntimeException e) {
      // 503: no partition has a healthy leader
      return "DOWN";
    }
  }

  private List<Usage> usage() {
    ZoneId zone = ZoneId.systemDefault();
    OffsetDateTime now = OffsetDateTime.now(zone);
    OffsetDateTime today = LocalDate.now(zone).atStartOfDay(zone).toOffsetDateTime();
    Map<String, OffsetDateTime> periods = Map.of("TODAY", today, "LAST_7_DAYS", now.minusDays(7),
        "LAST_30_DAYS", now.minusDays(30));
    List<String> order = List.of("TODAY", "LAST_7_DAYS", "LAST_30_DAYS");
    Map<String, CompletableFuture<UsageMetricsStatisticsItem>> futures = new TreeMap<>();
    for (String p : order) {
      futures.put(p, CompletableFuture.supplyAsync(() -> camunda.newUsageMetricsRequest(periods.get(p), now)
          .send().join()));
    }
    List<Usage> result = new ArrayList<>();
    for (String p : order) {
      try {
        UsageMetricsStatisticsItem m = futures.get(p).join();
        result.add(new Usage(p, periods.get(p).toInstant(), now.toInstant(), m.getProcessInstances(),
            m.getDecisionInstances(), m.getAssignees()));
      } catch (RuntimeException e) {
        LOG.debug("Usage metrics for {} not available: {}", p, e.getMessage());
      }
    }
    return result;
  }

  static List<Broker> brokers(Topology topology) {
    return topology.getBrokers().stream()
        .sorted(Comparator.comparingInt(BrokerInfo::getNodeId))
        .map(b -> new Broker(b.getNodeId(), b.getAddress(), b.getVersion(),
            (int) b.getPartitions().stream().filter(PartitionInfo::isLeader).count(), b.getPartitions().size(),
            b.getPartitions().stream().allMatch(p -> p.getHealth() == PartitionBrokerHealth.HEALTHY)))
        .toList();
  }

  static List<Partition> partitions(Topology topology) {
    Map<Integer, List<Replica>> replicas = new TreeMap<>();
    Map<Integer, Integer> leaders = new TreeMap<>();
    for (BrokerInfo b : topology.getBrokers()) {
      for (PartitionInfo p : b.getPartitions()) {
        replicas.computeIfAbsent(p.getPartitionId(), k -> new ArrayList<>())
            .add(new Replica(b.getNodeId(), String.valueOf(p.getRole()), String.valueOf(p.getHealth())));
        if (p.getRole() == PartitionBrokerRole.LEADER) {
          leaders.put(p.getPartitionId(), b.getNodeId());
        }
      }
    }
    // A partition that no broker reports at all has no replica left
    for (int id = 1; id <= topology.getPartitionsCount(); id++) {
      replicas.putIfAbsent(id, new ArrayList<>());
    }
    return replicas.entrySet().stream()
        .map(e -> new Partition(e.getKey(), leaders.get(e.getKey()),
            e.getValue().stream().sorted(Comparator.comparingInt(Replica::nodeId)).toList(),
            leaders.containsKey(e.getKey()) && e.getValue().stream().allMatch(r -> "HEALTHY".equals(r.health()))))
        .toList();
  }

  static List<Warning> warnings(String status, Topology topology, List<Broker> brokers, List<Partition> partitions,
      Client client) {
    List<Warning> w = new ArrayList<>();
    if (!"UP".equals(status)) {
      w.add(new Warning("bad", "The cluster reports DOWN: no partition has a healthy leader, so no command is processed."));
    }
    for (Partition p : partitions) {
      if (p.leaderNodeId() == null) {
        w.add(new Warning("bad", "Partition " + p.partitionId() + " has no leader: instances on it don't move "
            + "until a broker takes over."));
      } else if (!p.healthy()) {
        w.add(new Warning("warn", "Partition " + p.partitionId() + " has an unhealthy replica."));
      }
    }
    if (brokers.size() < topology.getClusterSize()) {
      w.add(new Warning("bad", (topology.getClusterSize() - brokers.size()) + " of " + topology.getClusterSize()
          + " brokers don't answer."));
    }
    String gateway = topology.getGatewayVersion();
    brokers.stream().filter(b -> b.version() != null && !b.version().equals(gateway))
        .forEach(b -> w.add(new Warning("warn", "Broker " + b.nodeId() + " runs " + b.version()
            + ", the gateway " + gateway + " (a rolling update in progress?).")));
    if (gateway != null && client.version() != null && !minor(gateway).equals(minor(client.version()))) {
      w.add(new Warning("warn", "The app's Camunda client is " + client.version() + ", the cluster " + gateway
          + ". Keep the client on the cluster's minor version."));
    }
    if (topology.getReplicationFactor() == 1) {
      w.add(new Warning("info", "Replication factor 1: each partition has one copy. Fine for a laptop (Camunda 8 Run); "
          + "in production, 3 copies keep a partition going when a broker fails."));
    }
    return w;
  }

  static Client client(CamundaClientConfiguration c) {
    return new Client(CLIENT_VERSION, String.valueOf(c.getRestAddress()), String.valueOf(c.getGrpcAddress()),
        c.getDefaultTenantId(), c.getNumJobWorkerExecutionThreads(), c.getDefaultJobWorkerMaxJobsActive(),
        String.valueOf(c.getDefaultJobTimeout()), String.valueOf(c.getDefaultJobPollInterval()),
        String.valueOf(c.getDefaultRequestTimeout()), c.getDefaultJobWorkerStreamEnabled(),
        String.valueOf(c.getDefaultMessageTimeToLive()));
  }

  static String minor(String version) {
    String[] parts = version.split("[.-]");
    return parts.length >= 2 ? parts[0] + "." + parts[1] : version;
  }

  private static String versionOf(Class<?> type) {
    Package p = type.getPackage();
    return p == null ? null : p.getImplementationVersion();
  }

  private static long millisSince(long nanos) {
    return (System.nanoTime() - nanos) / 1_000_000;
  }

  private static String rootMessage(Throwable e) {
    Throwable t = e;
    while (t.getCause() != null && t.getCause() != t) {
      t = t.getCause();
    }
    return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
  }
}
