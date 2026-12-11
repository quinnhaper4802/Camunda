package com.example.orders.api;

import com.example.orders.process.TaskTimes;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /ops/task-times: how long people take with the user tasks, per kind and per person. */
@RestController
@Validated
public class TaskTimesController {

  private final TaskTimes times;

  public TaskTimesController(TaskTimes times) {
    this.times = times;
  }

  @GetMapping("/ops/task-times")
  public TaskTimes.Report report(@RequestParam(defaultValue = "7") @Min(1) @Max(90) int days) {
    return times.report(days);
  }
}
