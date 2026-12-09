package com.example.orders.api;

import com.example.orders.ops.RepairService;
import com.example.orders.ops.RepairService.LogEntry;
import com.example.orders.ops.RepairService.MigrationReport;
import com.example.orders.ops.RepairService.RepairView;
import com.example.orders.process.OpsProcessService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator tools (process instance modification and migration).
 *
 * <ul>
 *   <li>GET /orders/{id}/repair: where the order's instance is, which repairs fit, the operator log</li>
 *   <li>POST /orders/{id}/repair: carry out one repair</li>
 *   <li>GET /ops/processes: every process version that still has running instances</li>
 *   <li>POST /ops/migrations: move running instances of one version to the newest version</li>
 *   <li>GET /ops/log: the latest operator actions</li>
 * </ul>
 */
@Validated
@RestController
public class OpsController {

  /** Body of POST /orders/{id}/repair. */
  public record RepairRequest(
      @NotNull @Pattern(regexp = "MOVE_TO_LATEST|RETRY_SHIPPING|SHIP_MANUALLY|RERUN_AI_REVIEW",
          message = "must be MOVE_TO_LATEST, RETRY_SHIPPING, SHIP_MANUALLY or RERUN_AI_REVIEW") String action) {}

  /** Body of POST /ops/migrations. */
  public record MigrationRequest(
      @NotBlank String processId,
      @NotNull @Min(1) Integer fromVersion,
      @Min(1) @Max(100) Integer limit) {}

  private final RepairService repairs;
  private final OpsProcessService ops;

  public OpsController(RepairService repairs, OpsProcessService ops) {
    this.repairs = repairs;
    this.ops = ops;
  }

  @GetMapping("/orders/{orderId}/repair")
  public RepairView repairOptions(@PathVariable String orderId) {
    return repairs.view(orderId);
  }

  @PostMapping("/orders/{orderId}/repair")
  public ResponseEntity<LogEntry> repair(@PathVariable String orderId, @Valid @RequestBody RepairRequest request,
      Principal user) {
    return ResponseEntity.ok(repairs.repair(orderId, request.action(), user.getName()));
  }

  @GetMapping("/ops/processes")
  public List<OpsProcessService.ProcessInfo> processes() {
    return ops.processes();
  }

  @PostMapping("/ops/migrations")
  public MigrationReport migrate(@Valid @RequestBody MigrationRequest request, Principal user) {
    int limit = request.limit() == null ? 25 : request.limit();
    return repairs.migrate(request.processId(), request.fromVersion(), limit, user.getName());
  }

  @GetMapping("/ops/log")
  public Map<String, Object> log(@RequestParam(defaultValue = "30") @Min(1) @Max(200) int limit) {
    return Map.of("entries", repairs.latest(limit));
  }
}
