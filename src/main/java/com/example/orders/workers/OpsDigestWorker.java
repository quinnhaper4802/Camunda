package com.example.orders.workers;

import com.example.orders.digest.OpsDigests;
import com.example.orders.notifications.Outbox;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The service tasks of ops-digest. */
@Component
public class OpsDigestWorker {

  private final OpsDigests digests;
  private final Outbox outbox;
  private final String recipient;

  public OpsDigestWorker(OpsDigests digests, Outbox outbox, @Value("${app.digest.recipient:ops@example.com}") String recipient) {
    this.digests = digests;
    this.outbox = outbox;
    this.recipient = recipient;
  }

  /** digestTrigger is only there when the message started it; the timer start has no variables. */
  @JobWorker(type = "ops-digest-collect")
  public Map<String, Object> collect(ActivatedJob job, @Variable(name = "digestTrigger", optional = true) String trigger,
      @Variable(name = "requestedBy", optional = true) String requestedBy) {
    var d = digests.collect(job.getProcessInstanceKey(), trigger, requestedBy);
    return Map.of("digestId", d.digestId(), "attention", d.attention().size());
  }

  /** Header "template": OPS_DIGEST (all quiet) or OPS_DIGEST_ATTENTION. Sent once, even if the job comes again. */
  @JobWorker(type = "ops-digest-send")
  public void send(ActivatedJob job, @Variable String digestId, @CustomHeaders Map<String, String> headers) {
    var d = digests.get(digestId);
    outbox.send(job, "DIGEST", digestId, recipient, headers.getOrDefault("template", "OPS_DIGEST"), d.text());
    digests.sent(digestId, recipient);
  }
}
