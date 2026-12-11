package com.example.orders.api;

import com.example.orders.process.Throughput;
import java.time.DateTimeException;
import java.time.ZoneId;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Instances started, completed, cancelled and in progress, by the hour or by the day. */
@RestController
public class ThroughputController {

  private final Throughput throughput;

  public ThroughputController(Throughput throughput) {
    this.throughput = throughput;
  }

  /** zone: the time zone whose hours and days are counted. */
  @GetMapping("/ops/throughput/{processId}")
  public Throughput.Report report(@PathVariable String processId,
      @RequestParam(defaultValue = "WEEK") Throughput.Window window, @RequestParam(defaultValue = "UTC") String zone) {
    try {
      return throughput.report(processId, window, ZoneId.of(zone));
    } catch (DateTimeException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown time zone " + zone + ".");
    }
  }
}
