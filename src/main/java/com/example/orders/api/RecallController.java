package com.example.orders.api;

import com.example.orders.process.RecallProcessService;
import com.example.orders.recall.RecallEntity;
import com.example.orders.recall.RecallService;
import com.example.orders.recall.RecallService.RecallView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Product recalls (HTTP Basic auth).
 *
 * <ul>
 *   <li>POST /inventory/{sku}/recall: recall a product (starts recall-process, which broadcasts
 *       the "ProductRecalled" signal to every running order)</li>
 *   <li>GET /recalls: all recalls, newest first</li>
 *   <li>GET /recalls/{id}: one recall with stopped orders and the notices sent</li>
 * </ul>
 */
@Validated
@RestController
public class RecallController {

  /** Body of POST /inventory/{sku}/recall. */
  public record RecallRequest(@NotBlank @Size(max = 300) String reason) {}

  private final RecallService recalls;
  private final RecallProcessService process;

  public RecallController(RecallService recalls, RecallProcessService process) {
    this.recalls = recalls;
    this.process = process;
  }

  @PostMapping("/inventory/{sku}/recall")
  public ResponseEntity<RecallView> recall(
      @PathVariable @Pattern(regexp = InventoryController.SKU_PATTERN) String sku,
      @Valid @RequestBody RecallRequest request) {
    RecallEntity recall = recalls.create(sku, request.reason().trim()); // 404 unknown, 409 recalled
    try {
      recalls.attachProcess(recall.getRecallId(), process.start(recall));
    } catch (RuntimeException e) {
      recalls.abort(recall.getRecallId()); // Camunda unreachable: the product can be sold again
      throw e;
    }
    return ResponseEntity.accepted()
        .location(URI.create("/recalls/" + recall.getRecallId()))
        .body(recalls.recall(recall.getRecallId()));
  }

  @GetMapping("/recalls")
  public List<RecallView> all() {
    return recalls.recalls();
  }

  @GetMapping("/recalls/{recallId}")
  public RecallView one(@PathVariable String recallId) {
    return recalls.recall(recallId);
  }
}
