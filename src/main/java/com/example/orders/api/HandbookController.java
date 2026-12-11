package com.example.orders.api;

import com.example.orders.process.Handbook;
import com.example.orders.process.Handbook.Guide;
import com.example.orders.process.HeatmapService;
import com.example.orders.process.OpsProcessService;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.ProcessDefinition;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The app's processes in words, from the version that new instances use. */
@RestController
public class HandbookController {

  private final CamundaClient camunda;
  private final HeatmapService heatmap;
  /** By process definition key: a deployed version never changes. */
  private final Map<Long, Guide> guides = new ConcurrentHashMap<>();

  public HandbookController(CamundaClient camunda, HeatmapService heatmap) {
    this.camunda = camunda;
    this.heatmap = heatmap;
  }

  @GetMapping("/ops/handbook/{processId}")
  public Guide guide(@PathVariable String processId) {
    Guide guide = OpsProcessService.PROCESSES.contains(processId) ? newest(processId) : null;
    if (guide == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No process " + processId + " in this app.");
    }
    return guide;
  }

  @GetMapping("/ops/handbook/{processId}.md")
  public ResponseEntity<byte[]> file(@PathVariable String processId) {
    return download(processId + "-handbook.md", List.of(guide(processId)));
  }

  /** Every process of the app in one document. */
  @GetMapping("/ops/handbook.md")
  public ResponseEntity<byte[]> all() {
    return download("process-handbook.md", OpsProcessService.PROCESSES.stream().map(this::newest).filter(Objects::nonNull).toList());
  }

  private static ResponseEntity<byte[]> download(String name, List<Guide> guides) {
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
        .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
        .body(Handbook.markdown(guides).getBytes(StandardCharsets.UTF_8));
  }

  private Guide newest(String processId) {
    List<ProcessDefinition> found = camunda.newProcessDefinitionSearchRequest()
        .filter(f -> f.processDefinitionId(processId)).sort(s -> s.version().desc()).page(p -> p.limit(1)).send().join().items();
    if (found.isEmpty()) {
      return null;
    }
    ProcessDefinition d = found.get(0);
    return guides.computeIfAbsent(d.getProcessDefinitionKey(),
        key -> Handbook.of(processId, d.getName(), d.getVersion(), heatmap.xml(key)));
  }
}
