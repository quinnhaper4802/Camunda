package com.example.orders.api;

import com.example.orders.process.DeployedResources;
import com.example.orders.process.DeployedResources.File;
import com.example.orders.process.DeployedResources.Type;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Everything deployed in Camunda, and any version of it as a file. */
@RestController
public class DeployedController {

  private final DeployedResources resources;

  public DeployedController(DeployedResources resources) {
    this.resources = resources;
  }

  @GetMapping("/ops/resources")
  public DeployedResources.Overview overview() {
    return resources.overview();
  }

  /** Always a download: the browser must not render a file somebody deployed as a page of this app. */
  @GetMapping("/ops/resources/{type}/{key}")
  public ResponseEntity<byte[]> file(@PathVariable Type type, @PathVariable long key) {
    File file = resources.file(type, key);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.name()).build().toString())
        .header("X-Content-Type-Options", "nosniff")
        .contentType(type == Type.FORM ? MediaType.APPLICATION_JSON : new MediaType("application", "xml", StandardCharsets.UTF_8))
        .body(file.content().getBytes(StandardCharsets.UTF_8));
  }
}
