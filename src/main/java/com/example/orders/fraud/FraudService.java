package com.example.orders.fraud;

import com.example.orders.config.AppProperties;
import com.example.orders.order.FraudCheck;
import com.example.orders.order.OrderService;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * The three fraud checks of order-process. Each one looks at one thing, records its result on
 * the order and returns it; the process decides what the results mean together.
 */
@Service
public class FraudService {

  public static final String EMAIL = "EMAIL";
  public static final String VELOCITY = "VELOCITY";
  public static final String GIFT_CARD = "GIFT_CARD";

  /** Throwaway mailbox providers (a red flag, not a block). */
  static final Set<String> DISPOSABLE_DOMAINS =
      Set.of("mailinator.com", "yopmail.com", "trashmail.com", "guerrillamail.com", "temp-mail.test");

  private final OrderService orders;
  private final AppProperties properties;
  private final Blocklist blocklist;

  public FraudService(OrderService orders, AppProperties properties, Blocklist blocklist) {
    this.orders = orders;
    this.properties = properties;
    this.blocklist = blocklist;
  }

  /**
   * On the blocklist: blocks the order or is a red flag, as its entry says (the configured domains block).
   * Otherwise a disposable mailbox is a red flag.
   */
  public FraudCheck checkEmail(String orderId, String email) {
    String domain = domainOf(email);
    var listed = blocklist.check(email, orderId);
    FraudCheck result;
    if (listed.isPresent()) {
      boolean block = Blocklist.BLOCK.equals(listed.get().action());
      result = new FraudCheck(EMAIL, true, block, listed.get().reason());
    } else if (DISPOSABLE_DOMAINS.contains(domain)) {
      result = new FraudCheck(EMAIL, true, false, "Disposable e-mail address (" + domain + ")");
    } else {
      result = new FraudCheck(EMAIL, false, false, "E-mail address looks fine");
    }
    return record(orderId, result);
  }

  /** Many orders from the same address in a short time: a red flag. */
  public FraudCheck checkVelocity(String orderId, String email) {
    var window = properties.fraud().velocityWindow();
    long others = orders.countRecentOrders(email, Instant.now().minus(window), orderId);
    String span = window.toMinutes() > 0 ? window.toMinutes() + " min" : window.toSeconds() + " s";
    FraudCheck result = others >= properties.fraud().velocityLimit()
        ? new FraudCheck(VELOCITY, true, false, "%d other orders from this address in the last %s".formatted(others, span))
        : new FraudCheck(VELOCITY, false, false, "%d other order%s in the last %s".formatted(others, others == 1 ? "" : "s", span));
    return record(orderId, result);
  }

  /** The gift card already paid for another customer's order: a red flag. */
  public FraudCheck checkGiftCard(String orderId, String email, String giftCardCode) {
    long others = orders.countOtherGiftCardCustomers(giftCardCode, email);
    FraudCheck result = others > 0
        ? new FraudCheck(GIFT_CARD, true, false, "Gift card %s already used by %d other customer%s"
            .formatted(giftCardCode, others, others == 1 ? "" : "s"))
        : new FraudCheck(GIFT_CARD, false, false, "Gift card " + giftCardCode + " not used by anyone else");
    return record(orderId, result);
  }

  private FraudCheck record(String orderId, FraudCheck result) {
    orders.recordFraudCheck(orderId, result);
    return result;
  }

  static String domainOf(String email) {
    int at = email == null ? -1 : email.lastIndexOf('@');
    return at < 0 ? "" : email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
  }
}
