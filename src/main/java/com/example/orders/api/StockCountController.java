package com.example.orders.api;

import com.example.orders.process.StockCountProcessService;
import com.example.orders.stockcount.StockCounts;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.security.Principal;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Stock counts (stock-count): start one, count the shelves, approve big corrections. */
@RestController
@Validated
public class StockCountController {

  public record StartRequest(@Size(max = 50) List<@Size(max = 64) String> skus) {}

  public record CountRequest(@NotNull @Min(0) @Max(1_000_000) Integer counted) {}

  public record DecisionRequest(@NotNull Boolean approved) {}

  private final StockCountProcessService process;
  private final StockCounts counts;

  public StockCountController(StockCountProcessService process, StockCounts counts) {
    this.process = process;
    this.counts = counts;
  }

  @PostMapping("/stock-counts")
  public ResponseEntity<StockCounts.Count> start(@Valid @RequestBody(required = false) StartRequest request, Principal user) {
    var c = process.start(request == null ? null : request.skus(), user == null ? null : user.getName());
    return ResponseEntity.created(URI.create("/stock-counts/" + c.countId())).body(c);
  }

  @GetMapping("/stock-counts")
  public List<StockCounts.Count> latest(@RequestParam(defaultValue = "5") @Min(1) @Max(50) int limit) {
    return counts.latest(limit);
  }

  @GetMapping("/stock-counts/{countId}")
  public StockCounts.Count get(@PathVariable String countId) {
    return counts.get(countId);
  }

  @PostMapping("/stock-counts/{countId}/lines/{sku}")
  public StockCounts.Count count(@PathVariable String countId, @PathVariable String sku, @Valid @RequestBody CountRequest request,
      Principal user) {
    return process.count(countId, sku, request.counted(), user == null ? null : user.getName());
  }

  @PostMapping("/stock-counts/{countId}/approval")
  public StockCounts.Count decide(@PathVariable String countId, @Valid @RequestBody DecisionRequest request, Principal user) {
    return process.decide(countId, request.approved(), user == null ? null : user.getName());
  }
}
