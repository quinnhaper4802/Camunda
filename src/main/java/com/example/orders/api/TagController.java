package com.example.orders.api;

import com.example.orders.tags.OrderTags;
import com.example.orders.tags.OrderTags.TagCount;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.security.Principal;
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

/** Tags on orders, and the orders that have a tag. */
@Validated
@RestController
public class TagController {

  public record TagRequest(@NotBlank @Size(max = 60) String tag) {}

  public record FindRequest(@NotEmpty @Size(max = 200) List<@NotBlank String> orderIds) {}

  private final OrderTags tags;

  public TagController(OrderTags tags) {
    this.tags = tags;
  }

  @GetMapping("/orders/{orderId}/tags")
  public List<String> list(@PathVariable String orderId) {
    return tags.of(orderId);
  }

  /** Returns all tags of the order. Adding one it already has changes nothing. */
  @PostMapping("/orders/{orderId}/tags")
  public List<String> add(@PathVariable String orderId, @Valid @RequestBody TagRequest request, Principal user) {
    return tags.add(orderId, request.tag(), user.getName());
  }

  @DeleteMapping("/orders/{orderId}/tags/{tag}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void remove(@PathVariable String orderId, @PathVariable String tag) {
    tags.remove(orderId, tag);
  }

  /** For a list of orders: the tags of each (only those that have any). A POST because of the ids. */
  @PostMapping("/orders/tags/find")
  public Map<String, List<String>> find(@Valid @RequestBody FindRequest request) {
    return tags.ofAll(request.orderIds());
  }

  @GetMapping("/order-tags")
  public List<TagCount> all() {
    return tags.all();
  }

  @GetMapping("/order-tags/{tag}/orders")
  public List<OrderView> orders(@PathVariable String tag, @RequestParam(defaultValue = "200") @Min(1) @Max(200) int limit) {
    return tags.ordersWith(tag, limit).stream().map(OrderView::of).toList();
  }
}
