package com.example.orders.api;

import com.example.orders.activity.ActivityLog;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /activity: the change history, newest first. */
@RestController
@Validated
public class ActivityController {

  private final ActivityLog activity;

  public ActivityController(ActivityLog activity) {
    this.activity = activity;
  }

  @GetMapping("/activity")
  public ActivityLog.Page find(@RequestParam(defaultValue = "") @Size(max = 100) String q,
      @RequestParam(defaultValue = "") @Size(max = 64) String user, @RequestParam(defaultValue = "false") boolean failed,
      @RequestParam(required = false) Long before, @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
    return activity.find(q, user, failed, before, limit);
  }
}
