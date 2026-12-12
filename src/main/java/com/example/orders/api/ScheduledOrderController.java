package com.example.orders.api;

import com.example.orders.model.OrderRequest;
import com.example.orders.process.ScheduledOrderProcessService;
import com.example.orders.scheduled.ScheduledOrders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Orders placed later (scheduled-order): schedule, look, cancel. */
@RestController
@Validated
public class ScheduledOrderController {

  /** {@code order}: the same body as POST /orders. */
  public record ScheduleRequest(@NotNull Instant placeAt, @NotNull @Valid OrderRequest order) {}

  private final ScheduledOrderProcessService process;
  private final ScheduledOrders scheduled;

  public ScheduledOrderController(ScheduledOrderProcessService process, ScheduledOrders scheduled) {
    this.process = process;
    this.scheduled = scheduled;
  }

  @PostMapping("/scheduled-orders")
  public ResponseEntity<ScheduledOrders.View> schedule(@Valid @RequestBody ScheduleRequest request, Principal user) {
    var v = process.schedule(request.order(), request.placeAt(), user == null ? null : user.getName());
    return ResponseEntity.created(URI.create("/scheduled-orders/" + v.scheduleId())).body(v);
  }

  @GetMapping("/scheduled-orders")
  public ScheduledOrders.Overview list(@RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit) {
    return scheduled.overview(limit);
  }

  @GetMapping("/scheduled-orders/{scheduleId}")
  public ScheduledOrders.View get(@PathVariable String scheduleId) {
    return scheduled.get(scheduleId);
  }

  @PostMapping("/scheduled-orders/{scheduleId}/cancel")
  public ResponseEntity<Map<String, Object>> cancel(@PathVariable String scheduleId) {
    process.cancel(scheduleId);
    return ResponseEntity.accepted().body(Map.of("scheduleId", scheduleId, "status", "CANCEL_SENT"));
  }
}
