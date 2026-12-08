package com.example.orders.process;

import java.util.List;
import java.util.Map;

/**
 * Live view of an order's process instance(s), read from Camunda's search API.
 * Camunda's search data is eventually consistent: it can lag a moment behind the engine.
 */
public record ProcessStatus(
    boolean available,
    String state,
    boolean hasIncident,
    List<Step> activeSteps,
    List<IncidentInfo> incidents,
    Map<String, Object> aiReview,
    String note) {

  public record Step(String process, String elementId, String elementName, String type) {}

  public record IncidentInfo(String process, String elementId, String errorType, String errorMessage) {}

  public static ProcessStatus unavailable(String note) {
    return new ProcessStatus(false, "UNKNOWN", false, List.of(), List.of(), null, note);
  }
}
