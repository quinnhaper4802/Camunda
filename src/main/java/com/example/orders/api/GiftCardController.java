package com.example.orders.api;

import com.example.orders.giftcards.GiftCardEntity;
import com.example.orders.giftcards.GiftCardService;
import com.example.orders.giftcards.GiftCardService.GiftCardView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Issue gift cards and look at their balance and bookings. Orders pay with them via "giftCardCode". */
@RestController
@RequestMapping("/gift-cards")
public class GiftCardController {

  /** Body of POST /gift-cards. */
  public record IssueRequest(
      @DecimalMin(value = "1", message = "must be at least 1 EUR")
      @DecimalMax(value = "10000", message = "must be at most 10,000 EUR") double amount,
      @Email @Size(max = 200) String recipientEmail) {}

  private final GiftCardService giftCards;

  public GiftCardController(GiftCardService giftCards) {
    this.giftCards = giftCards;
  }

  @PostMapping
  public ResponseEntity<GiftCardView> issue(@Valid @RequestBody IssueRequest request) {
    GiftCardEntity card = giftCards.issue(request.amount(), request.recipientEmail());
    return ResponseEntity.created(URI.create("/gift-cards/" + card.getCode()))
        .body(giftCards.giftCard(card.getCode()));
  }

  @GetMapping
  public List<GiftCardView> all() {
    return giftCards.giftCards();
  }

  @GetMapping("/{code}")
  public GiftCardView one(@PathVariable String code) {
    return giftCards.giftCard(code);
  }
}
