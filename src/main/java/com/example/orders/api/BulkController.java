package com.example.orders.api;

import com.example.orders.ops.BulkActionService;
import com.example.orders.ops.BulkActionService.BulkView;
import com.example.orders.ops.BulkActionService.Candidate;
import com.example.orders.ops.BulkActionService.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bulk actions on selected orders, run as Camunda batch operations.
 *
 * <ul>
 *   <li>GET /ops/bulk/candidates?kind=INCIDENT|OUTDATED: orders worth a bulk action</li>
 *   <li>POST /ops/bulk: retry incidents or move to the newest version, for up to 50 orders</li>
 *   <li>GET /ops/bulk: the latest bulk actions with their progress</li>
 *   <li>GET /ops/bulk/{batchOperationKey}: one bulk action, instance by instance</li>
 * </ul>
 */
@Validated
@RestController
public class BulkController {

  /** Body of POST /ops/bulk. */
  public record BulkRequest(
      @NotNull @Pattern(regexp = "RETRY_INCIDENTS|MOVE_TO_LATEST", message = "must be RETRY_INCIDENTS or MOVE_TO_LATEST")
      String action,
      @NotEmpty @Size(max = BulkActionService.MAX_ORDERS, message = "1 to 50 orders at a time")
      List<@NotBlank @Size(max = 64) String> orderIds) {}

  private final BulkActionService bulk;

  public BulkController(BulkActionService bulk) {
    this.bulk = bulk;
  }

  @GetMapping("/ops/bulk/candidates")
  public List<Candidate> candidates(
      @RequestParam(defaultValue = "INCIDENT") @Pattern(regexp = "INCIDENT|OUTDATED", message = "must be INCIDENT or OUTDATED") String kind,
      @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
    return bulk.candidates("INCIDENT".equals(kind), limit);
  }

  /** 202 when at least one batch was started (they run in the background), 200 when there was nothing to do. */
  @PostMapping("/ops/bulk")
  public ResponseEntity<Result> run(@Valid @RequestBody BulkRequest request, Principal user) {
    Result result = bulk.run(request.action(), request.orderIds(), user == null ? "api" : user.getName());
    return ResponseEntity.status(result.batches().isEmpty() ? HttpStatus.OK : HttpStatus.ACCEPTED).body(result);
  }

  @GetMapping("/ops/bulk")
  public List<BulkView> recent(@RequestParam(defaultValue = "10") @Min(1) @Max(50) int limit) {
    return bulk.recent(limit);
  }

  @GetMapping("/ops/bulk/{batchOperationKey}")
  public BulkView get(@PathVariable String batchOperationKey) {
    return bulk.get(batchOperationKey);
  }
}
