package com.example.orders.api;

import com.example.orders.tracking.OrderTracking;
import com.example.orders.tracking.OrderTracking.Link;
import com.example.orders.tracking.OrderTracking.Tracking;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The customer's tracking page (no login, signed link) and the staff's way to get that link. */
@RestController
public class TrackingController {

  private final OrderTracking tracking;

  public TrackingController(OrderTracking tracking) {
    this.tracking = tracking;
  }

  /** Public (see SecurityConfig): only with the right token. */
  @GetMapping("/track/{orderId}")
  public ResponseEntity<Tracking> track(@PathVariable String orderId, @RequestParam(name = "t", required = false) String token) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tracking.track(orderId, token));
  }

  @GetMapping("/orders/{orderId}/tracking-link")
  public Link link(@PathVariable String orderId) {
    return tracking.link(orderId);
  }
}
