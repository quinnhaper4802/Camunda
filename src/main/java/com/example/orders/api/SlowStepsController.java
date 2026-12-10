package com.example.orders.api;

import com.example.orders.process.SlowSteps;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Instances waiting in a step much longer than that step usually takes. */
@RestController
public class SlowStepsController {

  private final SlowSteps slowSteps;

  public SlowStepsController(SlowSteps slowSteps) {
    this.slowSteps = slowSteps;
  }

  /** factor: how many times the step's usual (90th percentile) time counts as "much longer", 1.5 to 10. */
  @GetMapping("/ops/slow-steps")
  public SlowSteps.Overview overview(@RequestParam(defaultValue = "2") double factor) {
    if (!(factor >= 1.5 && factor <= 10)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "factor must be between 1.5 and 10.");
    }
    return slowSteps.overview(Math.round(factor * 10) / 10.0);
  }
}
