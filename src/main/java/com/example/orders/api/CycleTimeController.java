package com.example.orders.api;

import com.example.orders.process.CycleTimes;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** How long a process's instances take, how the running ones compare and where the time goes. */
@Validated
@RestController
public class CycleTimeController {

  private final CycleTimes cycleTimes;

  public CycleTimeController(CycleTimes cycleTimes) {
    this.cycleTimes = cycleTimes;
  }

  @GetMapping("/ops/cycle-times/{processId}")
  public CycleTimes.Report report(@PathVariable String processId,
      @RequestParam(defaultValue = "WEEK") CycleTimes.Window window,
      @RequestParam(required = false) @Min(1) @Max(43_200) Integer targetMinutes) {
    return cycleTimes.report(processId, window, targetMinutes);
  }
}
