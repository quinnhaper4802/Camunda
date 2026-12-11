package com.example.orders.workers;

import com.example.orders.notifications.Outbox;
import com.example.orders.waitlist.Waitlist;
import com.example.orders.waitlist.Waitlist.Entry;
import io.camunda.client.annotation.CustomHeaders;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import io.camunda.client.api.response.ActivatedJob;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The "Notify customer: ..." tasks of waitlist-process, told apart by the "template" header. */
@Component
public class WaitlistWorker {

  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(ZoneOffset.UTC);
  private final Waitlist waitlist;
  private final Outbox outbox;

  public WaitlistWorker(Waitlist waitlist, Outbox outbox) {
    this.waitlist = waitlist;
    this.outbox = outbox;
  }

  @JobWorker(type = "waitlist-notify")
  public void notify(ActivatedJob job, @Variable String waitlistId, @CustomHeaders Map<String, String> headers) {
    String template = headers.getOrDefault("template", "GENERIC");
    Entry e = waitlist.notified(waitlistId, template);
    String text = text(template, e);
    if (text != null) {
      outbox.send(job, "WAITLIST", waitlistId, e.customerEmail(), template, text);
    }
  }

  /** Null: nothing to send (the customer left the list themselves). */
  static String text(String template, Entry e) {
    String product = e.productName() == null ? e.sku() : e.productName();
    return switch (template) {
      case "WAITLIST_JOINED" -> "You're on the waitlist for %s. We'll tell you when it's back, until %s."
          .formatted(product, DAY.format(e.waitUntil()));
      case "BACK_IN_STOCK" -> "%s is back in stock. Order it soon: everybody who was waiting heard it at the same time."
          .formatted(product);
      case "WAITLIST_EXPIRED" -> "%s didn't come back in time, so your place on the waitlist ended. You can join again."
          .formatted(product);
      default -> null;
    };
  }
}
