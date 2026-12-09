package com.example.orders.api;

import com.example.orders.process.HeatmapService;
import com.example.orders.process.HeatmapService.Heatmap;
import com.example.orders.process.HeatmapService.Waiting;
import com.example.orders.process.HeatmapService.Window;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Process heatmap: where the instances of a process are, per step.
 *
 * <ul>
 *   <li>GET /ops/heatmap/{processId}?window=RUNNING|DAY|ALL: counts per step, oldest waiting</li>
 *   <li>GET /ops/heatmap/{processId}/steps/{elementId}: the instances waiting there</li>
 *   <li>GET /ops/heatmap/{processId}/diagram: the newest version's BPMN, to draw</li>
 * </ul>
 */
@Validated
@RestController
public class HeatmapController {

  private final HeatmapService heatmaps;

  public HeatmapController(HeatmapService heatmaps) {
    this.heatmaps = heatmaps;
  }

  @GetMapping("/ops/heatmap/{processId}")
  public Heatmap heatmap(@PathVariable String processId, @RequestParam(defaultValue = "RUNNING") Window window) {
    return heatmaps.heatmap(processId, window);
  }

  @GetMapping("/ops/heatmap/{processId}/steps/{elementId}")
  public Map<String, Object> waiting(@PathVariable String processId, @PathVariable String elementId,
      @RequestParam(defaultValue = "10") @Min(1) @Max(50) int limit) {
    List<Waiting> waiting = heatmaps.waiting(processId, elementId, limit);
    return Map.of("processId", processId, "elementId", elementId, "instances", waiting);
  }

  @GetMapping(value = "/ops/heatmap/{processId}/diagram", produces = MediaType.APPLICATION_XML_VALUE)
  public ResponseEntity<String> diagram(@PathVariable String processId) {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_XML).body(heatmaps.diagram(processId));
  }
}
