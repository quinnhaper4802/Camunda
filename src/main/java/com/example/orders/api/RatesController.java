package com.example.orders.api;

import com.example.orders.shipping.ShippingRates;
import com.example.orders.shipping.ShippingRates.Rates;
import com.example.orders.shipping.ShippingRates.RuleChange;
import com.example.orders.shipping.ShippingRates.VersionView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shipping rates: the results of the shipping-carrier decision table. A change is deployed as a new
 * version of the DMN; earlier versions can be deployed again.
 */
@Validated
@RestController
public class RatesController {

  public record RuleRequest(@NotNull String ruleId, String carrier, String service, BigDecimal cost, Integer days) {}

  public record UpdateRequest(@NotNull Integer baseVersion, @NotEmpty @Size(max = 50) List<@Valid RuleRequest> rules,
      @Size(max = 200) String note) {}

  public record RestoreRequest(@NotNull Integer baseVersion, @Size(max = 200) String note) {}

  private final ShippingRates rates;

  public RatesController(ShippingRates rates) {
    this.rates = rates;
  }

  @GetMapping("/shipping/rates")
  public Rates current() {
    return rates.current();
  }

  @PutMapping("/shipping/rates")
  public Rates update(@Valid @RequestBody UpdateRequest request, Principal user) {
    return rates.update(request.baseVersion(),
        request.rules().stream().map(r -> new RuleChange(r.ruleId(), r.carrier(), r.service(), r.cost(), r.days())).toList(),
        request.note(), user.getName());
  }

  @GetMapping("/shipping/rates/versions")
  public List<VersionView> versions(@RequestParam(defaultValue = "10") @Min(1) @Max(50) int limit) {
    return rates.versions(limit);
  }

  @PostMapping("/shipping/rates/versions/{version}/restore")
  public Rates restore(@PathVariable int version, @Valid @RequestBody RestoreRequest request, Principal user) {
    return rates.restore(version, request.baseVersion(), request.note(), user.getName());
  }

  /** The newest DMN, to open in Camunda Modeler or put back into src/main/resources/camunda. */
  @GetMapping(value = "/shipping/rates/dmn", produces = MediaType.APPLICATION_XML_VALUE)
  public ResponseEntity<String> dmn() {
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"shipping-carrier.dmn\"")
        .body(rates.currentXml());
  }
}
