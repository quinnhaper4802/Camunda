package com.example.orders.api;

import com.example.orders.process.ClusterInfo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The Camunda cluster the app runs against: status, topology, usage, client settings. */
@RestController
public class ClusterController {

  private final ClusterInfo cluster;

  public ClusterController(ClusterInfo cluster) {
    this.cluster = cluster;
  }

  @GetMapping("/ops/cluster")
  public ClusterInfo.Report cluster() {
    return cluster.report();
  }
}
