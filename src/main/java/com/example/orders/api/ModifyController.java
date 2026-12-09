package com.example.orders.api;

import com.example.orders.order.OrderService;
import com.example.orders.process.StepMover;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Moving an order's instance to another step (process instance modification). */
@RestController
public class ModifyController {

  private final StepMover mover;
  private final OrderService orders;

  public ModifyController(StepMover mover, OrderService orders) {
    this.mover = mover;
    this.orders = orders;
  }

  public record MoveRequest(
      @NotNull Long instanceKey,
      @NotNull @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_.-]{0,99}", message = "an element id") String activate,
      @Size(max = 50) List<Long> terminate,
      @Size(max = 4000) String variables) {}

  /** The order's running instances, the steps active in one of them, and the steps it can be moved to. */
  @GetMapping("/orders/{orderId}/modify")
  public StepMover.Options options(@PathVariable String orderId, @RequestParam(required = false) Long instance) {
    return mover.options(orders.get(orderId).getProcessInstanceKey(), instance);
  }

  @PostMapping("/orders/{orderId}/modify")
  public StepMover.Moved move(@PathVariable String orderId, @Valid @RequestBody MoveRequest request, Principal user) {
    return mover.move(orders.get(orderId).getProcessInstanceKey(), orderId, request.instanceKey(), request.activate(),
        request.terminate(), request.variables(), user.getName());
  }
}
