package com.example.orders.webhooks;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * A webhook receiver inside the app, to try the webhooks without a server of your own:
 * {@code /webhook-test/{name}?failFirst=2} answers 503 to the first two attempts of every delivery.
 * Kept in memory: at most 20 names with their latest 50 calls.
 */
@Component
public class TestReceiver {

  static final int NAMES = 20;
  static final int CALLS = 50;

  public record Call(Instant at, String deliveryId, String event, int attempt, int answered, boolean signed, String body) {}

  private final Map<String, Deque<Call>> calls = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Deque<Call>> eldest) {
      return size() > NAMES;
    }
  };
  private final Map<String, Integer> attempts = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
      return size() > NAMES * CALLS;
    }
  };

  /** The status to answer with. */
  public synchronized int receive(String name, String deliveryId, String event, String signature, int failFirst, String body) {
    int n = attempts.merge(name + "/" + deliveryId, 1, Integer::sum);
    int answer = n <= failFirst ? 503 : 204;
    Deque<Call> list = calls.computeIfAbsent(name, k -> new ArrayDeque<>());
    list.addFirst(new Call(Instant.now(), deliveryId, event, n, answer, signature != null && signature.startsWith("sha256="),
        body == null || body.length() <= 2000 ? body : body.substring(0, 2000)));
    while (list.size() > CALLS) list.removeLast();
    return answer;
  }

  public synchronized List<Call> calls(String name) {
    return new ArrayList<>(calls.getOrDefault(name, new ArrayDeque<>()));
  }
}
