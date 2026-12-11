package com.example.orders.api;

import com.example.orders.process.ModelCheck;
import com.example.orders.process.ModelCheck.Finding;
import com.example.orders.process.ModelCheck.Report;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The model check of the app's BPMN and DMN files. */
@RestController
@Validated
public class ModelCheckController {

  private final ModelCheck check;

  public ModelCheckController(ModelCheck check) {
    this.check = check;
  }

  /** severity: only findings of this severity (the counts stay complete). */
  @GetMapping("/ops/model-check")
  public Report report(@RequestParam(required = false) @Pattern(regexp = "ERROR|WARNING|INFO") String severity) {
    Report r = check.report();
    if (severity == null) {
      return r;
    }
    List<Finding> only = r.findings().stream().filter(f -> f.severity().equals(severity)).toList();
    return new Report(r.files(), r.processes(), r.decisions(), r.workers(), r.counts(), only);
  }
}
