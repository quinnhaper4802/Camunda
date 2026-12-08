package com.example.orders.api;

import com.example.orders.config.AppProperties;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Settings the web dashboard (src/main/resources/static) needs at startup.
 * The dashboard itself is plain static files served by Spring Boot at http://localhost:8081/.
 */
@RestController
public class DashboardController {

  private final AppProperties properties;

  public DashboardController(AppProperties properties) {
    this.properties = properties;
  }

  @GetMapping("/dashboard/config")
  public Map<String, Object> config() {
    AppProperties.Ui ui = properties.ui();
    return Map.of(
        "operateUrl", ui.operateUrl(),
        "tasklistUrl", ui.tasklistUrl(),
        "webhookUrl", ui.webhookUrl(),
        "aiModel", properties.ai().model());
  }
}
