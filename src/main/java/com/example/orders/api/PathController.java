package com.example.orders.api;

import com.example.orders.order.OrderService;
import com.example.orders.process.HeatmapService;
import com.example.orders.process.InstancePath;
import com.example.orders.returns.ReturnService;
import com.example.orders.support.SupportCaseService;
import io.camunda.client.api.command.ClientHttpException;
import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The path an order, a return or a support case took through its diagram (and the paths of the
 * instances it called), and the BPMN of any deployed version to draw it on.
 */
@RestController
public class PathController {

  private final InstancePath paths;
  private final HeatmapService diagrams;
  private final OrderService orders;
  private final ReturnService returns;
  private final SupportCaseService cases;

  public PathController(InstancePath paths, HeatmapService diagrams, OrderService orders, ReturnService returns,
      SupportCaseService cases) {
    this.paths = paths;
    this.diagrams = diagrams;
    this.orders = orders;
    this.returns = returns;
    this.cases = cases;
  }

  @GetMapping("/orders/{orderId}/path")
  public InstancePath.PathView order(@PathVariable String orderId, @RequestParam(required = false) Long instance) {
    return paths.of(orders.get(orderId).getProcessInstanceKey(), instance);
  }

  @GetMapping("/returns/{returnId}/path")
  public InstancePath.PathView returned(@PathVariable String returnId, @RequestParam(required = false) Long instance) {
    return paths.of(returns.get(returnId).getProcessInstanceKey(), instance);
  }

  @GetMapping("/support-cases/{caseId}/path")
  public InstancePath.PathView supportCase(@PathVariable String caseId, @RequestParam(required = false) Long instance) {
    return paths.of(cases.get(caseId).getProcessInstanceKey(), instance);
  }

  /** A deployed version never changes, so the browser may keep it. */
  @GetMapping(value = "/ops/diagrams/{processDefinitionKey}", produces = MediaType.APPLICATION_XML_VALUE)
  public ResponseEntity<String> diagram(@PathVariable long processDefinitionKey) {
    String xml;
    try {
      xml = diagrams.xml(processDefinitionKey);
    } catch (ClientHttpException e) {
      if (e.code() == 404) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No process definition " + processDefinitionKey + ".");
      }
      throw e;
    }
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_XML)
        .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
        .body(xml);
  }
}
