package com.example.orders.workers;

import com.example.orders.order.OrderService;
import com.example.orders.order.OrderService.AddressChange;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.Variable;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** "Change delivery address" in the event subprocess "Customer changes address" of order-process. */
@Component
public class AddressWorker {

  private static final Logger LOG = LoggerFactory.getLogger(AddressWorker.class);

  private final OrderService orders;

  public AddressWorker(OrderService orders) {
    this.orders = orders;
  }

  /**
   * Applies the requested address unless the parcel is already with the carrier. requestedAddress
   * comes with the message that started this event subprocess. When the change is applied, the
   * returned shippingAddress replaces the order's process variable, so Operate and the later steps
   * see the new address. (A shipping-process instance that already runs got its own copy of the
   * variables when the call activity started: "Ship order" therefore reads the address from the
   * database, not from its variables.)
   */
  @JobWorker(type = "change-address")
  public Map<String, Object> changeAddress(@Variable String orderId, @Variable String requestedAddress) {
    AddressChange change = orders.changeAddress(orderId, requestedAddress);
    Map<String, Object> result = new HashMap<>();
    Map<String, Object> outcome = new HashMap<>();
    outcome.put("applied", change.applied());
    outcome.put("reason", change.reason());
    result.put("addressChange", outcome);
    if (change.applied()) {
      result.put("shippingAddress", change.address());
      LOG.info("[change-address] order={} now ships to \"{}\"", orderId, change.address());
    } else {
      LOG.info("[change-address] order={} refused: {}", orderId, change.reason());
    }
    return result;
  }
}
