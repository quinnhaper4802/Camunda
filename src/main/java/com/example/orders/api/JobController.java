package com.example.orders.api;

import com.example.orders.process.JobMonitor;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The job monitor: what the job workers and connectors are doing, per job type. */
@Validated
@RestController
public class JobController {

  private final JobMonitor monitor;

  public JobController(JobMonitor monitor) {
    this.monitor = monitor;
  }

  @GetMapping("/ops/jobs")
  public JobMonitor.Overview overview() {
    return monitor.overview();
  }

  @GetMapping("/ops/jobs/{type}")
  public JobMonitor.TypeDetail type(
      @PathVariable @Pattern(regexp = "[A-Za-z0-9:._-]{1,100}", message = "a job type") String type,
      @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
    return monitor.detail(type, limit);
  }
}
