package com.example.orders.api;

import com.example.orders.process.InstanceFinder;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Process instances of every process, found by a variable's value. */
@Validated
@RestController
public class FindController {

  private final InstanceFinder finder;

  public FindController(InstanceFinder finder) {
    this.finder = finder;
  }

  @GetMapping("/ops/find")
  public InstanceFinder.Result find(@RequestParam(required = false) String name, @RequestParam String value,
      @RequestParam(defaultValue = "EXACT") InstanceFinder.Match match,
      @RequestParam(required = false) ProcessInstanceState state,
      @RequestParam(required = false) String processId,
      @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
    return finder.find(name, value, match, state, processId, limit);
  }
}
