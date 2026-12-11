package com.example.orders.api;

import com.example.orders.notifications.Outbox;
import com.example.orders.process.WaitlistProcessService;
import com.example.orders.waitlist.Waitlist;
import com.example.orders.waitlist.Waitlist.Entry;
import com.example.orders.waitlist.Waitlist.Overview;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Back-in-stock waitlist: one waitlist-process instance per waiting customer. */
@RestController
@Validated
public class WaitlistController {

  /** days: how long to wait at most (30 if left out). */
  public record JoinRequest(@NotBlank @Size(max = 64) String sku, @NotBlank @Size(max = 200) String email,
      @Min(1) @Max(365) Integer days) {}

  private final Waitlist waitlist;
  private final WaitlistProcessService process;
  private final Outbox outbox;

  public WaitlistController(Waitlist waitlist, WaitlistProcessService process, Outbox outbox) {
    this.waitlist = waitlist;
    this.process = process;
    this.outbox = outbox;
  }

  @PostMapping("/waitlist")
  @ResponseStatus(HttpStatus.CREATED)
  public Entry join(@Valid @RequestBody JoinRequest request) {
    return process.join(request.sku().strip(), request.email(), request.days() == null ? 30 : request.days());
  }

  @GetMapping("/waitlist")
  public Overview list(@RequestParam(required = false) String sku,
      @RequestParam(required = false) @Pattern(regexp = "WAITING|NOTIFIED|EXPIRED|LEFT") String status,
      @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
    return waitlist.overview(sku == null || sku.isBlank() ? null : sku.strip(), status, limit);
  }

  @GetMapping("/waitlist/{waitlistId}")
  public Entry get(@PathVariable String waitlistId) {
    return waitlist.get(waitlistId);
  }

  @GetMapping("/waitlist/{waitlistId}/notifications")
  public List<Outbox.Message> notifications(@PathVariable String waitlistId) {
    waitlist.get(waitlistId);
    return outbox.of("WAITLIST", waitlistId);
  }

  /** The customer leaves the list: the instance ends at "Left". */
  @DeleteMapping("/waitlist/{waitlistId}")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public Map<String, String> leave(@PathVariable String waitlistId) {
    process.leave(waitlistId);
    return Map.of("waitlistId", waitlistId, "status", "LEAVING");
  }
}
