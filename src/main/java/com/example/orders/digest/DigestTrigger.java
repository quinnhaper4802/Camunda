package com.example.orders.digest;

import io.camunda.client.CamundaClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Sends the digest now: publishes "OpsDigestRequested", the second start event of ops-digest (no correlation key). */
@Component
public class DigestTrigger {

  public static final String REQUESTED_MESSAGE = "OpsDigestRequested";
  private final CamundaClient camunda;

  public DigestTrigger(CamundaClient camunda) {
    this.camunda = camunda;
  }

  public long request(String requestedBy) {
    Map<String, Object> variables = new HashMap<>();
    variables.put("digestTrigger", OpsDigests.REQUESTED);
    variables.put("requestedBy", requestedBy);
    return camunda.newPublishMessageCommand().messageName(REQUESTED_MESSAGE).withoutCorrelationKey()
        .timeToLive(Duration.ZERO).variables(variables).send().join().getMessageKey();
  }
}
