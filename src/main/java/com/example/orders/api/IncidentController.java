package com.example.orders.api;

import com.example.orders.process.IncidentGroups;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Every open incident in Camunda, grouped by what went wrong. */
@RestController
public class IncidentController {

  private final IncidentGroups incidents;

  public IncidentController(IncidentGroups incidents) {
    this.incidents = incidents;
  }

  @GetMapping("/ops/incidents")
  public IncidentGroups.Overview overview() {
    return incidents.overview();
  }
}
