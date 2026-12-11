package com.example.orders.api;

import com.example.orders.feedback.Feedback;
import com.example.orders.feedback.Feedback.Summary;
import com.example.orders.feedback.Feedback.View;
import com.example.orders.notifications.Outbox;
import com.example.orders.process.FeedbackProcessService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Customer feedback on delivered orders (feedback-process). */
@RestController
@Validated
public class FeedbackController {

  public record AnswerRequest(@NotNull @Min(1) @Max(5) Integer rating, @Size(max = 1000) String comment) {}

  private final Feedback feedback;
  private final FeedbackProcessService process;
  private final Outbox outbox;

  public FeedbackController(Feedback feedback, FeedbackProcessService process, Outbox outbox) {
    this.feedback = feedback;
    this.process = process;
    this.outbox = outbox;
  }

  @GetMapping("/feedback")
  public Summary summary(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days,
      @RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit) {
    return feedback.summary(days, limit);
  }

  @GetMapping("/orders/{orderId}/feedback")
  public View get(@PathVariable String orderId) {
    return feedback.get(orderId);
  }

  @GetMapping("/orders/{orderId}/feedback/notifications")
  public List<Outbox.Message> notifications(@PathVariable String orderId) {
    feedback.get(orderId);
    return outbox.of("FEEDBACK", orderId);
  }

  /** The customer's answer (publishes FeedbackGiven). */
  @PostMapping("/orders/{orderId}/feedback")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public View answer(@PathVariable String orderId, @Valid @RequestBody AnswerRequest request) {
    return process.answer(orderId, request.rating(), request.comment());
  }
}
