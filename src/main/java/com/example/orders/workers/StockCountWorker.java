package com.example.orders.workers;

import com.example.orders.stockcount.StockCountEntity.Status;
import com.example.orders.stockcount.StockCounts;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The service tasks of stock-count. */
@Component
public class StockCountWorker {

  private static final Logger LOG = LoggerFactory.getLogger(StockCountWorker.class);
  private final StockCounts counts;

  public StockCountWorker(StockCounts counts) {
    this.counts = counts;
  }

  /** Reads what the shelves said (the app keeps each line; the process has them in "counts" too). */
  @JobWorker(type = "stock-count-compare")
  public Map<String, Object> compare(@Variable String countId) {
    StockCounts.Comparison c = counts.compare(countId);
    LOG.info("[stock-count] {}: {} difference(s), approval {}", countId, c.differences().size(), c.needsApproval() ? "needed" : "not needed");
    return Map.of("anyDifference", c.anyDifference(), "needsApproval", c.needsApproval(), "differences", c.differences());
  }

  @JobWorker(type = "stock-count-correct")
  public Map<String, Object> correct(@Variable String countId) {
    return Map.of("corrected", counts.correct(countId));
  }

  /** Records how the count ended (header "outcome": MATCHED, REJECTED or EXPIRED). */
  @JobWorker(type = "stock-count-record")
  public void record(@Variable String countId, @CustomHeaders Map<String, String> headers) {
    counts.ended(countId, Status.valueOf(headers.getOrDefault("outcome", "MATCHED")));
  }
}
