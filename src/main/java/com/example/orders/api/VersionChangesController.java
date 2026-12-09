package com.example.orders.api;

import com.example.orders.process.VersionChanges;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What changed between two versions of a process, and what it means for migrating its running instances. */
@RestController
public class VersionChangesController {

  private final VersionChanges changes;

  public VersionChangesController(VersionChanges changes) {
    this.changes = changes;
  }

  @GetMapping("/ops/processes/{processId}/changes")
  public VersionChanges.Changes changes(@PathVariable String processId,
      @RequestParam(required = false) Integer from, @RequestParam(required = false) Integer to) {
    return changes.changes(processId, from, to);
  }
}
