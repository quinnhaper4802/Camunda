package com.example.orders.api;

import com.example.orders.digest.DigestTrigger;
import com.example.orders.digest.OpsDigests;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The daily ops digest (ops-digest process). */
@RestController
@Validated
public class OpsDigestController {

  public record Digests(String schedule, List<OpsDigests.Digest> digests) {}

  /** The cron of the timer start event in ops-digest.bpmn. */
  public static final String SCHEDULE = "every day at 07:00 UTC";

  private final OpsDigests digests;
  private final DigestTrigger trigger;

  public OpsDigestController(OpsDigests digests, DigestTrigger trigger) {
    this.digests = digests;
    this.trigger = trigger;
  }

  @GetMapping("/ops/digests")
  public Digests latest(@RequestParam(defaultValue = "5") @Min(1) @Max(50) int limit) {
    return new Digests(SCHEDULE, digests.latest(limit));
  }

  @GetMapping("/ops/digests/{digestId}")
  public OpsDigests.Digest get(@PathVariable String digestId) {
    return digests.get(digestId);
  }

  @PostMapping("/ops/digests")
  public ResponseEntity<Map<String, Object>> sendNow(Principal user) {
    return ResponseEntity.accepted().body(Map.of("messageKey", trigger.request(user == null ? null : user.getName())));
  }
}
