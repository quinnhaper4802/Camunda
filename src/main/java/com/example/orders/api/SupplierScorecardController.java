package com.example.orders.api;

import com.example.orders.suppliers.SupplierScorecard;
import com.example.orders.suppliers.SupplierScorecard.Card;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The suppliers compared, from the quotes of the last days. */
@Validated
@RestController
public class SupplierScorecardController {

  private final SupplierScorecard scorecard;

  public SupplierScorecardController(SupplierScorecard scorecard) {
    this.scorecard = scorecard;
  }

  @GetMapping("/suppliers/scorecard")
  public Card scorecard(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days) {
    return scorecard.card(days);
  }
}
