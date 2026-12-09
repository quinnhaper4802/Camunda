package com.example.orders.api;

import com.example.orders.inventory.NotReorderableException;
import com.example.orders.inventory.ProductNotFoundException;
import com.example.orders.inventory.ProductRecalledException;
import com.example.orders.order.OrderConflictException;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.promotions.InvalidPromoCodeException;
import com.example.orders.promotions.PromoCodeNotFoundException;
import com.example.orders.recall.RecallConflictException;
import com.example.orders.recall.RecallNotFoundException;
import com.example.orders.recall.RecalledProductException;
import com.example.orders.returns.ReturnConflictException;
import com.example.orders.returns.ReturnNotFoundException;
import com.example.orders.subscriptions.InvalidIntervalException;
import com.example.orders.subscriptions.SubscriptionConflictException;
import com.example.orders.subscriptions.SubscriptionNotFoundException;
import io.camunda.client.api.command.ClientException;
import jakarta.validation.ConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.NonNull;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Turns exceptions into RFC 9457 "problem+json" responses with the right HTTP status. */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @ExceptionHandler(OrderNotFoundException.class)
  ProblemDetail notFound(OrderNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Order not found", e.getMessage());
  }

  @ExceptionHandler(ProductNotFoundException.class)
  ProblemDetail productNotFound(ProductNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Product not found", e.getMessage());
  }

  @ExceptionHandler(NotReorderableException.class)
  ProblemDetail notReorderable(NotReorderableException e) {
    return problem(HttpStatus.CONFLICT, "Product can't be restocked", e.getMessage());
  }

  @ExceptionHandler(ProductRecalledException.class)
  ProblemDetail productRecalled(ProductRecalledException e) {
    return problem(HttpStatus.CONFLICT, "Product recalled", e.getMessage());
  }

  @ExceptionHandler(OrderConflictException.class)
  ProblemDetail conflict(OrderConflictException e) {
    return problem(HttpStatus.CONFLICT, "Order state conflict", e.getMessage());
  }

  @ExceptionHandler(PromoCodeNotFoundException.class)
  ProblemDetail promoCodeNotFound(PromoCodeNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Promo code not found", e.getMessage());
  }

  /** Same shape as a field validation error, so forms can show it next to the code field. */
  @ExceptionHandler(InvalidPromoCodeException.class)
  ProblemDetail invalidPromoCode(InvalidPromoCodeException e) {
    ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "Invalid request", "Some fields are invalid.");
    body.setProperty("errors", Map.of("promoCode", e.getMessage()));
    return body;
  }

  @ExceptionHandler(com.example.orders.giftcards.GiftCardNotFoundException.class)
  ProblemDetail giftCardNotFound(com.example.orders.giftcards.GiftCardNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Gift card not found", e.getMessage());
  }

  /** Same shape as a field validation error, so the order form can show it next to the gift card field. */
  @ExceptionHandler(com.example.orders.giftcards.InvalidGiftCardException.class)
  ProblemDetail invalidGiftCard(com.example.orders.giftcards.InvalidGiftCardException e) {
    ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "Invalid request", "Some fields are invalid.");
    body.setProperty("errors", Map.of("giftCardCode", e.getMessage()));
    return body;
  }

  @ExceptionHandler(com.example.orders.suppliers.RfqNotFoundException.class)
  ProblemDetail rfqNotFound(com.example.orders.suppliers.RfqNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Request for quotes not found", e.getMessage());
  }

  @ExceptionHandler(com.example.orders.suppliers.QuoteConflictException.class)
  ProblemDetail quoteConflict(com.example.orders.suppliers.QuoteConflictException e) {
    return problem(HttpStatus.CONFLICT, "Quote already given", e.getMessage());
  }

  @ExceptionHandler(RecallNotFoundException.class)
  ProblemDetail recallNotFound(RecallNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Recall not found", e.getMessage());
  }

  @ExceptionHandler(RecallConflictException.class)
  ProblemDetail recallConflict(RecallConflictException e) {
    return problem(HttpStatus.CONFLICT, "Recall not possible", e.getMessage());
  }

  /** Same shape as a field validation error, so the order form can show it next to the items. */
  @ExceptionHandler(RecalledProductException.class)
  ProblemDetail recalledProduct(RecalledProductException e) {
    ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "Invalid request", "Some fields are invalid.");
    body.setProperty("errors", Map.of("items", e.getMessage()));
    return body;
  }

  @ExceptionHandler(SubscriptionNotFoundException.class)
  ProblemDetail subscriptionNotFound(SubscriptionNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Subscription not found", e.getMessage());
  }

  @ExceptionHandler(SubscriptionConflictException.class)
  ProblemDetail subscriptionConflict(SubscriptionConflictException e) {
    return problem(HttpStatus.CONFLICT, "Subscription state conflict", e.getMessage());
  }

  /** Same shape as a field validation error, so the form can show it next to the interval. */
  @ExceptionHandler(InvalidIntervalException.class)
  ProblemDetail invalidInterval(InvalidIntervalException e) {
    ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "Invalid request", "Some fields are invalid.");
    body.setProperty("errors", Map.of("interval", e.getMessage()));
    return body;
  }

  @ExceptionHandler(ReturnNotFoundException.class)
  ProblemDetail returnNotFound(ReturnNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Return not found", e.getMessage());
  }

  @ExceptionHandler(ReturnConflictException.class)
  ProblemDetail returnConflict(ReturnConflictException e) {
    return problem(HttpStatus.CONFLICT, "Return not possible", e.getMessage());
  }

  @ExceptionHandler(com.example.orders.returns.PhotoProblemException.class)
  ProblemDetail photoProblem(com.example.orders.returns.PhotoProblemException e) {
    return problem(e.getStatus(), "Photo not possible", e.getMessage());
  }

  @ExceptionHandler(com.example.orders.support.SupportCaseNotFoundException.class)
  ProblemDetail supportCaseNotFound(com.example.orders.support.SupportCaseNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "Support case not found", e.getMessage());
  }

  @ExceptionHandler(com.example.orders.support.SupportConflictException.class)
  ProblemDetail supportConflict(com.example.orders.support.SupportConflictException e) {
    return problem(HttpStatus.CONFLICT, "Support step not possible", e.getMessage());
  }

  @ExceptionHandler(com.example.orders.ops.OpsConflictException.class)
  ProblemDetail opsConflict(com.example.orders.ops.OpsConflictException e) {
    return problem(HttpStatus.CONFLICT, "Repair not possible", e.getMessage());
  }

  @ExceptionHandler(ConstraintViolationException.class)
  ProblemDetail invalidParameter(ConstraintViolationException e) {
    return problem(HttpStatus.BAD_REQUEST, "Invalid request", e.getMessage());
  }

  /** Camunda is down, unreachable or rejected the command. */
  @ExceptionHandler(ClientException.class)
  ProblemDetail camundaFailed(ClientException e) {
    LOG.error("Camunda request failed", e);
    return problem(HttpStatus.BAD_GATEWAY, "Camunda request failed", e.getMessage());
  }

  /** Bean validation errors on the request body, with one message per invalid field. */
  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      @NonNull MethodArgumentNotValidException e, @NonNull HttpHeaders headers,
      @NonNull HttpStatusCode status, @NonNull WebRequest request) {
    Map<String, String> errors = new LinkedHashMap<>();
    e.getBindingResult().getFieldErrors()
        .forEach(fe -> errors.putIfAbsent(fe.getField(), fe.getDefaultMessage()));
    ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "Invalid request", "Some fields are invalid.");
    body.setProperty("errors", errors);
    return ResponseEntity.badRequest().body(body);
  }

  private static ProblemDetail problem(HttpStatus status, String title, String detail) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
    problem.setTitle(title);
    return problem;
  }
}
