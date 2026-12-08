package com.example.orders.api;

import com.example.orders.suppliers.QuoteService;
import com.example.orders.suppliers.QuoteService.RfqView;
import com.example.orders.suppliers.SupplierPortal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Requests for quotes from restock-process, and the suppliers' side: a supplier answers with
 * POST /quotes/{rfqId}/{supplier} (the simulated suppliers do the same thing internally).
 */
@RestController
@RequestMapping("/quotes")
public class QuoteController {

  /** Body of POST /quotes/{rfqId}/{supplier}: price per unit and delivery time. */
  public record AnswerRequest(
      @DecimalMin(value = "0.01", message = "must be at least 0.01 EUR")
      @DecimalMax(value = "100000", message = "must be at most 100,000 EUR") double unitPrice,
      @Min(value = 1, message = "must be at least 1 second")
      @Max(value = 2_592_000, message = "must be at most 30 days") long leadTimeSeconds) {}

  private final QuoteService quotes;
  private final SupplierPortal portal;

  public QuoteController(QuoteService quotes, SupplierPortal portal) {
    this.quotes = quotes;
    this.portal = portal;
  }

  @GetMapping
  public List<RfqView> latest(@RequestParam(required = false) String sku,
      @RequestParam(defaultValue = "30") int limit) {
    return quotes.latest(sku, Math.max(1, Math.min(limit, 200)));
  }

  @GetMapping("/{rfqId}")
  public RfqView one(@PathVariable String rfqId) {
    return quotes.rfq(rfqId);
  }

  /** A supplier's answer. 200 with "onTime" false if the quotes were already collected (kept, not used). */
  @PostMapping("/{rfqId}/{supplier}")
  public QuoteService.Answer answer(@PathVariable String rfqId, @PathVariable String supplier,
      @Valid @RequestBody AnswerRequest request) {
    return portal.answer(rfqId, supplier, BigDecimal.valueOf(request.unitPrice()),
        Duration.ofSeconds(request.leadTimeSeconds()));
  }
}
