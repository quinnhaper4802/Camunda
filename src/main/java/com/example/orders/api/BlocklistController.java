package com.example.orders.api;

import com.example.orders.fraud.Blocklist;
import com.example.orders.fraud.Blocklist.Entry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The fraud blocklist: addresses and domains whose orders are blocked or get a red flag. */
@RestController
public class BlocklistController {

  /** days: how long it stays on the list; none = until removed. */
  public record EntryRequest(@NotBlank @Size(max = 200) String value,
      @NotBlank @Pattern(regexp = "BLOCK|FLAG", message = "must be BLOCK or FLAG") String action,
      @NotBlank @Size(max = 200) String reason, @Min(1) @Max(3650) Integer days) {}

  private final Blocklist blocklist;

  public BlocklistController(Blocklist blocklist) {
    this.blocklist = blocklist;
  }

  @GetMapping("/fraud/blocklist")
  public List<Entry> list() {
    return blocklist.list();
  }

  @PostMapping("/fraud/blocklist")
  @ResponseStatus(HttpStatus.CREATED)
  public Entry add(@Valid @RequestBody EntryRequest request, Principal user) {
    return blocklist.add(request.value(), request.action(), request.reason(), request.days(), user.getName());
  }

  @DeleteMapping("/fraud/blocklist/{entryId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remove(@PathVariable String entryId, Principal user) {
    blocklist.remove(entryId, user.getName());
  }
}
