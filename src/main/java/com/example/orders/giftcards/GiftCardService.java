package com.example.orders.giftcards;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Gift cards and their bookings. Every change of a balance is one {@link GiftCardEntryEntity},
 * so the balance can always be explained, and each order books each kind at most once: a retried
 * job (or a second compensation) finds the earlier booking and changes nothing.
 */
@Service
public class GiftCardService {

  private static final Logger LOG = LoggerFactory.getLogger(GiftCardService.class);
  // No look-alikes (0/O, 1/I/L, 2/Z, 5/S, 8/B): customers type these codes from a printed card
  private static final String CODE_CHARS = "ACDEFGHJKMNPQRTUVWXY34679";
  private static final SecureRandom RANDOM = new SecureRandom();

  /** A gift card as shown in the API and dashboard, with its bookings, oldest first. */
  public record GiftCardView(String code, BigDecimal initialAmount, BigDecimal balance, String recipientEmail,
      Instant createdAt, List<Entry> entries) {}

  public record Entry(String kind, String orderId, BigDecimal amount, Instant createdAt) {}

  private final GiftCardRepository cards;
  private final GiftCardEntryRepository entries;

  public GiftCardService(GiftCardRepository cards, GiftCardEntryRepository entries) {
    this.cards = cards;
    this.entries = entries;
  }

  /** "gc-abcd-efgh " → "GC-ABCD-EFGH"; blank → null. */
  public static String normalize(String code) {
    return code == null || code.isBlank() ? null : code.trim().toUpperCase(Locale.ROOT);
  }

  @Transactional
  public GiftCardEntity issue(double amount, String recipientEmail) {
    BigDecimal value = money(BigDecimal.valueOf(amount));
    String code;
    do {
      code = "GC-" + random(4) + "-" + random(4);
    } while (cards.existsById(code));
    GiftCardEntity card = cards.save(new GiftCardEntity(code, value,
        recipientEmail == null || recipientEmail.isBlank() ? null : recipientEmail.trim()));
    entries.save(new GiftCardEntryEntity(code, null, GiftCardEntryEntity.ISSUED, value));
    LOG.info("[gift-cards] issued {} with {} EUR", code, value);
    return card;
  }

  /**
   * Checks a code when an order is placed, so the customer hears about a typo at once.
   * The balance can still change before the order pays; "Pay with gift card" takes what is left then.
   *
   * @throws InvalidGiftCardException if the code is unknown or the card is empty
   */
  @Transactional(readOnly = true)
  public void check(String code) {
    String normalized = normalize(code);
    if (normalized == null) {
      return;
    }
    GiftCardEntity card = cards.findById(normalized)
        .orElseThrow(() -> new InvalidGiftCardException("unknown gift card " + normalized));
    if (card.getBalance().signum() <= 0) {
      throw new InvalidGiftCardException("gift card " + normalized + " has no balance left");
    }
  }

  // ---------- Process steps (workers) ----------

  /**
   * "Pay with gift card": takes up to {@code toPay} from the card and returns what it took
   * (0 without a code, or if the card is unknown or empty by now).
   */
  @Transactional
  public BigDecimal redeem(String orderId, String code, BigDecimal toPay) {
    Optional<GiftCardEntryEntity> earlier = entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.REDEEMED);
    if (earlier.isPresent()) { // a retried job
      return earlier.get().getAmount().negate();
    }
    String normalized = normalize(code);
    if (normalized == null || toPay == null || toPay.signum() <= 0) {
      return BigDecimal.ZERO.setScale(2);
    }
    Optional<GiftCardEntity> found = cards.findForUpdate(normalized);
    if (found.isEmpty()) {
      LOG.warn("[gift-cards] order {}: gift card {} not found, the card pays everything", orderId, normalized);
      return BigDecimal.ZERO.setScale(2);
    }
    GiftCardEntity card = found.get();
    BigDecimal taken = money(card.getBalance().min(toPay));
    if (taken.signum() <= 0) {
      LOG.info("[gift-cards] order {}: gift card {} is empty", orderId, normalized);
      return BigDecimal.ZERO.setScale(2);
    }
    card.setBalance(card.getBalance().subtract(taken));
    entries.save(new GiftCardEntryEntity(normalized, orderId, GiftCardEntryEntity.REDEEMED, taken.negate()));
    LOG.info("[gift-cards] order {} paid {} EUR with {}; {} EUR left", orderId, taken, normalized, card.getBalance());
    return taken;
  }

  /** "Give gift card balance back" (compensation): returns what the order took, once. */
  @Transactional
  public BigDecimal restore(String orderId) {
    Optional<GiftCardEntryEntity> redeemed = entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.REDEEMED);
    if (redeemed.isEmpty()) {
      return BigDecimal.ZERO.setScale(2);
    }
    Optional<GiftCardEntryEntity> restored = entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.RESTORED);
    if (restored.isPresent()) {
      return restored.get().getAmount();
    }
    BigDecimal amount = redeemed.get().getAmount().negate();
    GiftCardEntity card = lock(redeemed.get().getCode());
    card.setBalance(card.getBalance().add(amount));
    entries.save(new GiftCardEntryEntity(card.getCode(), orderId, GiftCardEntryEntity.RESTORED, amount));
    LOG.info("[gift-cards] order {} didn't go through: {} EUR back on {}", orderId, amount, card.getCode());
    return amount;
  }

  /**
   * A return of the order was refunded: puts up to what the order paid with the card back on it,
   * once, and returns that amount (the rest goes back to the payment card).
   */
  @Transactional
  public BigDecimal creditReturn(String orderId, BigDecimal refund) {
    Optional<GiftCardEntryEntity> earlier = entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.RETURN_CREDIT);
    if (earlier.isPresent()) {
      return earlier.get().getAmount();
    }
    Optional<GiftCardEntryEntity> redeemed = entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.REDEEMED);
    if (redeemed.isEmpty() || refund == null || refund.signum() <= 0
        || entries.findByOrderIdAndKind(orderId, GiftCardEntryEntity.RESTORED).isPresent()) {
      return BigDecimal.ZERO.setScale(2);
    }
    BigDecimal amount = money(redeemed.get().getAmount().negate().min(refund));
    GiftCardEntity card = lock(redeemed.get().getCode());
    card.setBalance(card.getBalance().add(amount));
    entries.save(new GiftCardEntryEntity(card.getCode(), orderId, GiftCardEntryEntity.RETURN_CREDIT, amount));
    LOG.info("[gift-cards] return of order {}: {} EUR back on {}", orderId, amount, card.getCode());
    return amount;
  }

  // ---------- Reads ----------

  @Transactional(readOnly = true)
  public List<GiftCardView> giftCards() {
    return cards.findAllByOrderByCreatedAtDesc().stream().map(this::view).toList();
  }

  @Transactional(readOnly = true)
  public GiftCardView giftCard(String code) {
    String normalized = normalize(code);
    return view(cards.findById(normalized == null ? "" : normalized)
        .orElseThrow(() -> new GiftCardNotFoundException(normalized)));
  }

  private GiftCardView view(GiftCardEntity card) {
    List<Entry> booked = entries.findByCodeOrderByIdAsc(card.getCode()).stream()
        .map(e -> new Entry(e.getKind(), e.getOrderId(), e.getAmount(), e.getCreatedAt()))
        .toList();
    return new GiftCardView(card.getCode(), card.getInitialAmount(), card.getBalance(), card.getRecipientEmail(),
        card.getCreatedAt(), booked);
  }

  private GiftCardEntity lock(String code) {
    return cards.findForUpdate(code).orElseThrow(() -> new GiftCardNotFoundException(code));
  }

  private static BigDecimal money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP);
  }

  private static String random(int length) {
    StringBuilder s = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      s.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
    }
    return s.toString();
  }
}
